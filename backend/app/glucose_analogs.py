"""Where glucose usually went after moments that looked like the current one.

The six-hour line needs a believable shape, and a CGM slope says little beyond
half an hour. The stored history does: this module finds past moments with a
similar level, a similar course over the preceding three hours and a similar
time of day, and summarises how glucose moved during the six hours after them.
Only glucose is used; food and insulin are not modelled.
"""

from threading import Lock
from weakref import WeakKeyDictionary

import numpy as np
from sqlalchemy import func, select
from sqlalchemy.orm import Session

from .models import GlucoseReadingRecord

MINUTE = 60_000
BIN_MINUTES = 5
BIN_MS = BIN_MINUTES * MINUTE
DAY_BINS = 24 * 60 // BIN_MINUTES
HORIZON_BINS = 6 * 60 // BIN_MINUTES
HISTORY_MS = 180 * 24 * 60 * MINUTE
REFRESH_MS = 60 * MINUTE
MAX_FILLED_BINS = 3

# Offsets (in bins) at which the preceding course is compared, and how much
# each counts. The newest half hour matters most.
LAGS = np.array([1, 2, 3, 4, 6, 9, 12, 18, 24, 36])
LAG_WEIGHTS = np.array([1.0, 1.0, 1.0, 1.0, 1.0, 0.8, 0.8, 0.6, 0.5, 0.4])
LEVEL_WEIGHT = 0.6
COURSE_WEIGHT = 2.0
# mg/dL that one hour of time-of-day difference counts as.
HOUR_WEIGHT = 3.0
NEIGHBOURS = 40
MIN_NEIGHBOURS = 20
# Overlapping windows are one observation, not several.
MIN_SEPARATION_BINS = 12
LOW_QUANTILE = 0.08
HIGH_QUANTILE = 0.92
SMOOTHING_SIGMA_BINS = 2.5
SMOOTHING_RADIUS_BINS = 6


def _smooth(curve: np.ndarray, start: float) -> np.ndarray:
    """Remove sampling jitter from a curve that begins at `start` (time zero)."""
    offsets = np.arange(-SMOOTHING_RADIUS_BINS, SMOOTHING_RADIUS_BINS + 1)
    kernel = np.exp(-0.5 * (offsets / SMOOTHING_SIGMA_BINS) ** 2)
    kernel /= kernel.sum()
    padded = np.concatenate([
        np.full(SMOOTHING_RADIUS_BINS, start),
        curve,
        np.full(SMOOTHING_RADIUS_BINS, curve[-1]),
    ])
    return np.convolve(padded, kernel, "valid")


class AnalogHistory:
    """A regular five-minute glucose series prepared for similarity search."""

    def __init__(self, bins: np.ndarray, values: np.ndarray) -> None:
        self.first_bin = 0
        self.starts = np.empty(0, dtype=np.int64)
        self.levels = np.empty(0)
        self.course = np.empty((0, len(LAGS)))
        self.series = np.empty(0)
        if len(bins) < 2:
            return
        self.first_bin = int(bins[0])
        index = np.asarray(bins, dtype=np.int64) - self.first_bin
        raw = np.full(int(index[-1]) + 1, np.nan)
        raw[index] = values
        # A median of three neighbours drops single artefact bins.
        padded = np.concatenate([[np.nan], raw, [np.nan]])
        triples = np.lib.stride_tricks.sliding_window_view(padded, 3)
        known = np.isfinite(raw)
        smooth = raw.copy()
        smooth[known] = np.nanmedian(triples[known], axis=1)
        # Bridge short gaps only; longer ones stay unknown.
        positions = np.flatnonzero(known)
        self.series = np.interp(np.arange(len(raw)), positions, smooth[positions])
        for left, right in zip(positions[:-1], positions[1:]):
            if right - left - 1 > MAX_FILLED_BINS:
                self.series[left + 1:right] = np.nan

        reach = int(LAGS[-1])
        missing = np.concatenate([[0], np.cumsum(~np.isfinite(self.series))])
        span = reach + HORIZON_BINS + 1
        if len(self.series) < span:
            return
        complete = missing[span:] - missing[:-span] == 0
        self.starts = np.flatnonzero(complete) + reach
        self.levels = self.series[self.starts]
        self.course = self.levels[:, None] - self.series[self.starts[:, None] - LAGS]

    def project(
        self, at_ms: int, level: float, course: np.ndarray
    ) -> tuple[np.ndarray, np.ndarray, np.ndarray] | None:
        """Low, median and high for each five-minute step of the next six hours.

        `course` holds `level` minus the glucose at each of LAGS, NaN if unknown.
        """
        now = at_ms / BIN_MS
        # Only windows whose whole six hours had already passed.
        count = int(np.searchsorted(
            self.starts, now - self.first_bin - HORIZON_BINS, side="right"
        ))
        usable = np.isfinite(course)
        if count == 0 or not usable.any():
            return None
        starts = self.starts[:count]
        hours = np.abs((starts + self.first_bin - now) % DAY_BINS)
        hours = np.minimum(hours, DAY_BINS - hours) * BIN_MINUTES / 60
        shape = (self.course[:count][:, usable] - course[usable]) * LAG_WEIGHTS[usable]
        distance = (
            ((self.levels[:count] - level) * LEVEL_WEIGHT) ** 2
            + COURSE_WEIGHT ** 2 * (shape ** 2).mean(axis=1)
            + (hours * HOUR_WEIGHT) ** 2
        )
        chosen: list[int] = []
        for candidate in np.argsort(distance, kind="stable")[:4_000]:
            start = int(starts[candidate])
            if all(abs(start - other) >= MIN_SEPARATION_BINS for other in chosen):
                chosen.append(start)
                if len(chosen) == NEIGHBOURS:
                    break
        if len(chosen) < MIN_NEIGHBOURS:
            return None
        picked = np.array(chosen)
        futures = self.series[picked[:, None] + np.arange(1, HORIZON_BINS + 1)]
        futures = np.clip(futures - self.series[picked][:, None] + level, 20.0, 600.0)
        low, middle, high = np.quantile(
            futures, [LOW_QUANTILE, 0.5, HIGH_QUANTILE], axis=0
        )
        return _smooth(low, level), _smooth(middle, level), _smooth(high, level)


_cache: "WeakKeyDictionary[object, tuple[int, AnalogHistory]]" = WeakKeyDictionary()
_cache_lock = Lock()


def analog_history(session: Session, now_ms: int) -> AnalogHistory:
    """The prepared history, reloaded at most once an hour per database.

    A window counts only after its six hours have passed, so an hour-old copy
    loses nothing that matters.
    """
    engine = session.get_bind()
    with _cache_lock:
        cached = _cache.get(engine)
        if cached is not None and 0 <= now_ms - cached[0] < REFRESH_MS:
            return cached[1]
        bin_number = GlucoseReadingRecord.measured_at_ms.op("/")(BIN_MS)
        rows = session.execute(
            select(bin_number, func.avg(GlucoseReadingRecord.glucose_mg_dl))
            .where(
                GlucoseReadingRecord.measured_at_ms.between(now_ms - HISTORY_MS, now_ms),
                GlucoseReadingRecord.glucose_mg_dl.between(20, 600),
            )
            .group_by(bin_number)
            .order_by(bin_number)
        ).all()
        history = AnalogHistory(
            np.array([row[0] for row in rows], dtype=np.int64),
            np.array([row[1] for row in rows], dtype=float),
        )
        _cache[engine] = (now_ms, history)
        return history

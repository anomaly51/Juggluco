"""Short, conditional extrapolation from recent CGM measurements."""

from math import exp
from statistics import median

from sqlalchemy import func, select
from sqlalchemy.orm import Session

from .glucose_filter import despike
from .models import GlucoseReadingRecord, IntakeEventRecord
from .schemas import (
    ForecastAlertAssessment,
    ForecastAlertCrossing,
    ForecastCurrentResponse,
    ForecastPoint,
)

MINUTE = 60_000
HORIZON = 15
MAX_SAMPLE_AGE = 6 * MINUTE
MODEL = "trend-15-v1"
LONG_HORIZON = 120
LONG_MODEL = "trend-120-v1"
LONG_STEP = 5
# The recent direction fades out quickly: beyond 20-30 minutes a CGM trend says
# little, so the line levels off instead of running away. A backtest on noisy
# one-minute Libre data put this 30-minute fit with 15-minute damping on par
# with "no change" at two hours while still showing the current direction.
LONG_DAMPING_MINUTES = 15.0
LONG_FIT_WINDOW = 30 * MINUTE
LONG_SLOPE_WINDOW = 15 * MINUTE
LONG_ALERT_HORIZON = 15
DAY_PART_HORIZON = 360
DAY_PART_MODEL = "trend-360-v1"
# Nothing beyond the current direction can be told from glucose alone, so the
# six-hour line is one gentle bend: the trend, then a slow return to the usual
# level (the median of the last two weeks). A replay of 90 days showed the same
# error as a curve built from similar past moments, without its made-up waves.
# The first minutes stay the plain trend, so the advisory sees the same numbers.
RETURN_START_MINUTES = LONG_ALERT_HORIZON
RETURN_MINUTES = 120.0
RETURN_POWER = 1.5
USUAL_WINDOW = 14 * 24 * 60 * MINUTE
USUAL_BUCKET = 5 * MINUTE
USUAL_MIN_BUCKETS = 3 * 288
# Half of the replayed outcomes fell within this distance of the line.
DAY_PART_SPREAD = 48.0
DAY_PART_SPREAD_MINUTES = 65.0
# A raw reading this far from the despiked curve is treated as a sensor artefact.


def _reading_value(row: GlucoseReadingRecord) -> float | None:
    value = row.glucose_mg_dl
    return value if 20 <= value <= 600 else None


def _recent_slope(
    rows: list[GlucoseReadingRecord], latest: GlucoseReadingRecord
) -> float | None:
    samples: list[tuple[int, float]] = []
    for row in rows:
        if row.sensor_id != latest.sensor_id or row.sensor_generation != latest.sensor_generation:
            break
        value = _reading_value(row)
        if value is None:
            break
        at = row.measured_at_ms
        if samples:
            gap = samples[-1][0] - at
            if gap == 0:
                continue
            if gap > MAX_SAMPLE_AGE:
                break
        samples.append((at, value))
    if len(samples) < 3 or samples[0][0] - samples[-1][0] < 5 * MINUTE:
        return None

    slopes = [
        (new_value - old_value) * MINUTE / (new_at - old_at)
        for index, (new_at, new_value) in enumerate(samples)
        for old_at, old_value in samples[index + 1:]
        if new_at - old_at >= 2 * MINUTE
    ]
    slope = median(slopes)
    newest_at, newest_value = samples[0]
    _, recent_value = next(
        sample for sample in samples if newest_at - sample[0] >= 4 * MINUTE
    )
    # A reversal or a plateau in the freshest readings cancels the old trend.
    if slope * (newest_value - recent_value) <= 0:
        return 0.0
    return max(-4.0, min(4.0, slope))


def _advisory(
    current: float, anchor: int, points: list[ForecastPoint],
    max_lead_minutes: int = HORIZON,
) -> ForecastAlertAssessment:
    assessment = ForecastAlertAssessment(
        monitoring_status="shadow",
        delivery_eligible=False,
        suppressed_reasons=["trend_advisory_only"],
    )
    if not assessment.target_low_mg_dl <= current <= assessment.target_high_mg_dl:
        return assessment
    for point in points:
        if point.at_ms - anchor > max_lead_minutes * MINUTE:
            break
        value = point.median_mg_dl
        crossing = None
        if value < assessment.target_low_mg_dl:
            crossing = "low"
        elif value > assessment.target_high_mg_dl:
            crossing = "high"
        if crossing:
            candidate = ForecastAlertCrossing(
                direction=crossing,
                evidence="possible",
                crossing_at_ms=point.at_ms,
                lead_minutes=(point.at_ms - anchor) // MINUTE,
                predicted_median_mg_dl=value,
                interval_edge_mg_dl=value,
            )
            return assessment.model_copy(
                update={crossing: candidate, f"{crossing}_possible": candidate}
            )
    return assessment


def current_trend(session: Session, now_ms: int) -> ForecastCurrentResponse:
    latest = session.scalar(
        select(GlucoseReadingRecord)
        .order_by(
            GlucoseReadingRecord.measured_at_ms.desc(),
            GlucoseReadingRecord.reading_id.desc(),
        )
        .limit(1)
    )
    anchor = latest.measured_at_ms if latest is not None else None
    glucose = _reading_value(latest) if latest is not None else None
    result = ForecastCurrentResponse(
        status="no_data",
        generated_at_ms=now_ms,
        based_on_reading_at_ms=anchor,
        based_on_glucose_mg_dl=glucose,
        horizon_minutes=HORIZON,
        model_version=MODEL,
        confidence=0.0,
        points=[],
        activities=[],
        conditional_notice=(
            "Experimental estimate only. Assumes the recent glucose trend continues. "
            "Not for dosing."
        ),
    )
    if latest is None or anchor is None:
        return result
    if not 0 <= now_ms - anchor <= MAX_SAMPLE_AGE:
        return result.model_copy(update={"status": "stale"})
    if glucose is None or not 0 <= latest.received_at_ms - anchor <= MAX_SAMPLE_AGE:
        return result.model_copy(update={"status": "low_confidence"})

    start = anchor - HORIZON * MINUTE
    # A logged carbohydrate intake starts a fresh fit. The previous direction
    # can be misleading after food; use the observed response once it arrives.
    carb_at = session.scalar(
        select(func.max(IntakeEventRecord.occurred_at_ms)).where(
            IntakeEventRecord.occurred_at_ms.between(start, now_ms),
            IntakeEventRecord.created_at_ms <= now_ms,
            IntakeEventRecord.deleted_at_ms.is_(None),
            IntakeEventRecord.carbs_g > 0,
        )
    )
    if carb_at is not None:
        start = carb_at + 1
    readings = list(
        session.scalars(
            select(GlucoseReadingRecord)
            .where(GlucoseReadingRecord.measured_at_ms.between(start, anchor))
            .order_by(
                GlucoseReadingRecord.measured_at_ms.desc(),
                GlucoseReadingRecord.reading_id.desc(),
            )
            .limit(45)
        )
    )
    slope = _recent_slope(readings, latest)
    if slope is None:
        return result.model_copy(update={"status": "low_confidence"})
    points = []
    for step in (5, 10, HORIZON):
        value = round(max(20.0, min(600.0, glucose + step * slope)), 3)
        points.append(ForecastPoint(
            at_ms=anchor + step * MINUTE,
            median_mg_dl=value,
            low_mg_dl=value,
            high_mg_dl=value,
        ))
    return result.model_copy(update={
        "status": "ready",
        "points": points,
        "alert_assessment": _advisory(glucose, anchor, points),
    })


def _smoothed_window(
    rows: list[GlucoseReadingRecord], latest: GlucoseReadingRecord
) -> list[tuple[int, float]]:
    """The smoothed chart curve over the newest contiguous readings of the latest
    sensor, oldest first."""
    samples: list[tuple[int, float]] = []
    for row in rows:
        if row.sensor_id != latest.sensor_id or row.sensor_generation != latest.sensor_generation:
            break
        value = _reading_value(row)
        if value is None:
            continue
        at = row.measured_at_ms
        if samples:
            gap = samples[-1][0] - at
            if gap == 0:
                continue
            if gap > MAX_SAMPLE_AGE:
                break
        samples.append((at, value))
    samples.reverse()
    if not samples:
        return []
    filtered = despike([at for at, _ in samples], [value for _, value in samples])
    return [(at, smooth) for (at, _), smooth in zip(samples, filtered)]


def _smoothed_slope(smoothed: list[tuple[int, float]], anchor: int) -> float | None:
    """Theil-Sen slope (mg/dL per minute) of the recent smoothed curve."""
    recent = [point for point in smoothed if anchor - point[0] <= LONG_SLOPE_WINDOW]
    if len(recent) < 3 or recent[-1][0] - recent[0][0] < 5 * MINUTE:
        return None
    slopes = [
        (new_value - old_value) * MINUTE / (new_at - old_at)
        for index, (old_at, old_value) in enumerate(recent)
        for new_at, new_value in recent[index + 1:]
        if new_at - old_at >= 2 * MINUTE
    ]
    if not slopes:
        return None
    return max(-4.0, min(4.0, median(slopes)))


def _damped_step(level: float, slope: float, step: int) -> tuple[float, float, float]:
    """Low, median and high of the damped trend `step` minutes ahead."""
    change = slope * LONG_DAMPING_MINUTES * (1.0 - exp(-step / LONG_DAMPING_MINUTES))
    value = max(20.0, min(600.0, level + change))
    spread = 4.0 + 0.3 * step
    return max(20.0, value - spread), value, min(600.0, value + spread)


def _usual_level(session: Session, anchor: int) -> float | None:
    """Median glucose of the last two weeks, None with under three days of data.

    Five-minute averages keep one-minute stretches from outweighing sparse ones.
    """
    bucket = GlucoseReadingRecord.measured_at_ms.op("/")(USUAL_BUCKET)
    values = list(
        session.scalars(
            select(func.avg(GlucoseReadingRecord.glucose_mg_dl))
            .where(
                GlucoseReadingRecord.measured_at_ms.between(anchor - USUAL_WINDOW, anchor),
                GlucoseReadingRecord.glucose_mg_dl.between(20, 600),
            )
            .group_by(bucket)
        )
    )
    return median(values) if len(values) >= USUAL_MIN_BUCKETS else None


def _day_part_step(
    level: float, slope: float, usual: float | None, step: int
) -> tuple[float, float, float]:
    """Low, median and high of the six-hour line `step` minutes ahead."""
    _, value, _ = _damped_step(level, slope, step)
    if usual is not None and step > RETURN_START_MINUTES:
        elapsed = (step - RETURN_START_MINUTES) / RETURN_MINUTES
        value = usual + (value - usual) * exp(-(elapsed ** RETURN_POWER))
    spread = DAY_PART_SPREAD * (1.0 - exp(-step / DAY_PART_SPREAD_MINUTES))
    return max(20.0, value - spread), value, min(600.0, value + spread)


def _latest_reading(session: Session) -> GlucoseReadingRecord | None:
    return session.scalar(
        select(GlucoseReadingRecord)
        .order_by(
            GlucoseReadingRecord.measured_at_ms.desc(),
            GlucoseReadingRecord.reading_id.desc(),
        )
        .limit(1)
    )


def _readings_between(
    session: Session, start: int, end: int, limit: int
) -> list[GlucoseReadingRecord]:
    """Newest first."""
    return list(
        session.scalars(
            select(GlucoseReadingRecord)
            .where(GlucoseReadingRecord.measured_at_ms.between(start, end))
            .order_by(
                GlucoseReadingRecord.measured_at_ms.desc(),
                GlucoseReadingRecord.reading_id.desc(),
            )
            .limit(limit)
        )
    )


def current_long_trend(
    session: Session, now_ms: int, horizon: int = DAY_PART_HORIZON
) -> ForecastCurrentResponse:
    """The line drawn after the despiked chart.

    Six hours for current clients. The two-hour damped trend stays available
    for installed versions that still ask for it.
    """
    six_hours = horizon == DAY_PART_HORIZON
    latest = _latest_reading(session)
    anchor = latest.measured_at_ms if latest is not None else None
    result = ForecastCurrentResponse(
        status="no_data",
        generated_at_ms=now_ms,
        based_on_reading_at_ms=anchor,
        based_on_glucose_mg_dl=None,
        horizon_minutes=horizon,
        model_version=DAY_PART_MODEL if six_hours else LONG_MODEL,
        confidence=0.0,
        points=[],
        activities=[],
        conditional_notice=(
            "Approximate direction only. Not for dosing."
        ),
    )
    if latest is None or anchor is None:
        return result
    if not 0 <= now_ms - anchor <= MAX_SAMPLE_AGE:
        return result.model_copy(update={"status": "stale"})
    if not 0 <= latest.received_at_ms - anchor <= MAX_SAMPLE_AGE:
        return result.model_copy(update={"status": "low_confidence"})

    start = anchor - LONG_FIT_WINDOW - 10 * MINUTE
    carb_at = session.scalar(
        select(func.max(IntakeEventRecord.occurred_at_ms)).where(
            IntakeEventRecord.occurred_at_ms.between(start, now_ms),
            IntakeEventRecord.created_at_ms <= now_ms,
            IntakeEventRecord.deleted_at_ms.is_(None),
            IntakeEventRecord.carbs_g > 0,
        )
    )
    if carb_at is not None:
        start = carb_at + 1
    rows = _readings_between(session, start, anchor, 120)
    # Everything follows the smoothed chart: the line starts at the smoothed
    # current glucose and continues the smoothed curve's recent slope.
    smoothed = _smoothed_window(rows, latest)
    slope = _smoothed_slope(smoothed, anchor)
    if slope is None:
        return result.model_copy(update={"status": "low_confidence"})
    level = smoothed[-1][1]
    level = max(20.0, min(600.0, level))
    if six_hours:
        usual = _usual_level(session, anchor)
        steps = [
            _day_part_step(level, slope, usual, step)
            for step in range(LONG_STEP, horizon + 1, LONG_STEP)
        ]
    else:
        steps = [
            _damped_step(level, slope, step)
            for step in range(LONG_STEP, horizon + 1, LONG_STEP)
        ]
    points = [
        ForecastPoint(
            at_ms=anchor + (index + 1) * LONG_STEP * MINUTE,
            median_mg_dl=round(middle, 3),
            low_mg_dl=round(low, 3),
            high_mg_dl=round(high, 3),
        )
        for index, (low, middle, high) in enumerate(steps)
    ]
    return result.model_copy(update={
        "status": "ready",
        "based_on_glucose_mg_dl": round(level, 3),
        "points": points,
        "alert_assessment": _advisory(level, anchor, points, LONG_ALERT_HORIZON),
    })

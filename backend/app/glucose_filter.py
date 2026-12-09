"""Sensor-noise suppression shared by the trend estimate and the viewers.

Glucose cannot move by several mmol/L within a minute, so isolated jumps in
one-minute CGM data are sensor artefacts. The filter keeps the stored readings
untouched and only derives a display/estimation series:

1. A rolling median over readings within +-7 minutes removes short bursts of
   up to three bad readings.
2. A narrow Gaussian average (sigma 2 minutes, radius 6 minutes) of those
   medians removes the remaining minute-to-minute jitter.

A sustained excursion (longer than the median window) is kept on purpose, so a
real low or high is never hidden. The PWA (glucoseFilter.ts) and Android
(GlucoseNoiseFilter.java) use the same constants and must stay in step.
"""

from math import exp
from statistics import median

MINUTE = 60_000
MEDIAN_HALF_WINDOW_MS = 7 * MINUTE
SIGMA_MS = 2 * MINUTE
GAUSSIAN_RADIUS_MS = 3 * SIGMA_MS


def despike(times_ms: list[int], values: list[float]) -> list[float]:
    """Return filtered values for readings sorted by time (oldest first)."""
    count = len(values)
    if count != len(times_ms):
        raise ValueError("times and values must have the same length")
    if count < 3:
        return list(values)

    medians: list[float] = []
    left = right = 0
    for index, at in enumerate(times_ms):
        while times_ms[left] < at - MEDIAN_HALF_WINDOW_MS:
            left += 1
        while right + 1 < count and times_ms[right + 1] <= at + MEDIAN_HALF_WINDOW_MS:
            right += 1
        medians.append(median(values[left:right + 1]))

    smoothed: list[float] = []
    left = right = 0
    for index, at in enumerate(times_ms):
        while times_ms[left] < at - GAUSSIAN_RADIUS_MS:
            left += 1
        while right + 1 < count and times_ms[right + 1] <= at + GAUSSIAN_RADIUS_MS:
            right += 1
        weighted = total = 0.0
        for other in range(left, right + 1):
            offset = times_ms[other] - at
            weight = exp(-(offset * offset) / (2.0 * SIGMA_MS * SIGMA_MS))
            weighted += weight * medians[other]
            total += weight
        smoothed.append(weighted / total)
    return smoothed

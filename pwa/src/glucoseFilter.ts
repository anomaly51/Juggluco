import type { GlucoseReading } from './types'

// Keep these in step with backend/app/glucose_filter.py and
// Common/src/main/java/tk/glucodata/GlucoseNoiseFilter.java.
const MINUTE = 60_000
const MEDIAN_HALF_WINDOW_MS = 7 * MINUTE
const SIGMA_MS = 2 * MINUTE
const GAUSSIAN_RADIUS_MS = 3 * SIGMA_MS

function median(values: number[]): number {
  const sorted = [...values].sort((left, right) => left - right)
  const middle = sorted.length >> 1
  return sorted.length % 2 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2
}

/**
 * Suppresses sensor artefacts (one-minute jumps of several mmol/L) for display.
 * A rolling +-7 minute median removes short bursts; a narrow Gaussian average
 * removes the remaining jitter. Excursions longer than the window are kept.
 */
export function despike(timesMs: readonly number[], values: readonly number[]): number[] {
  const count = values.length
  if (count < 3) return [...values]

  const medians: number[] = []
  let left = 0
  let right = 0
  for (let index = 0; index < count; index += 1) {
    const at = timesMs[index]
    while (timesMs[left] < at - MEDIAN_HALF_WINDOW_MS) left += 1
    while (right + 1 < count && timesMs[right + 1] <= at + MEDIAN_HALF_WINDOW_MS) right += 1
    medians.push(median(values.slice(left, right + 1)))
  }

  const smoothed: number[] = []
  left = 0
  right = 0
  for (let index = 0; index < count; index += 1) {
    const at = timesMs[index]
    while (timesMs[left] < at - GAUSSIAN_RADIUS_MS) left += 1
    while (right + 1 < count && timesMs[right + 1] <= at + GAUSSIAN_RADIUS_MS) right += 1
    let weighted = 0
    let total = 0
    for (let other = left; other <= right; other += 1) {
      const offset = timesMs[other] - at
      const weight = Math.exp(-(offset * offset) / (2 * SIGMA_MS * SIGMA_MS))
      weighted += weight * medians[other]
      total += weight
    }
    smoothed.push(weighted / total)
  }
  return smoothed
}

/** Returns readings (oldest first) with smoothed glucose values; the input is not changed. */
export function smoothReadings(readings: readonly GlucoseReading[]): GlucoseReading[] {
  if (readings.length < 3) return [...readings]
  const sorted = [...readings].sort((left, right) => left.measuredAtMs - right.measuredAtMs)
  const filtered = despike(
    sorted.map((reading) => reading.measuredAtMs),
    sorted.map((reading) => reading.glucoseMgDl),
  )
  return sorted.map((reading, index) => ({
    ...reading,
    glucoseMgDl: Math.round(filtered[index] * 10) / 10,
  }))
}

const CURRENT_HISTORY_MS = 20 * 60_000

/** The current reading with the value the smoothed chart ends at. */
export function smoothedCurrent(
  history: readonly GlucoseReading[],
  current: GlucoseReading,
): GlucoseReading {
  const recent = history.filter((reading) =>
    reading.measuredAtMs >= current.measuredAtMs - CURRENT_HISTORY_MS
    && reading.measuredAtMs < current.measuredAtMs)
  const smoothed = smoothReadings([...recent, current])
  const last = smoothed.at(-1)
  return last && smoothed.length >= 3 ? { ...current, glucoseMgDl: last.glucoseMgDl } : current
}

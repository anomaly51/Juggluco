import type { ViewerSnapshot } from './types'

export const LONG_TREND_MODEL_VERSION = 'trend-360-v1'

/** Simple trend continuations served by the backend (not the learned model). */
export const TREND_MODEL_VERSIONS: readonly string[] = ['trend-15-v1', 'trend-120-v1', LONG_TREND_MODEL_VERSION]

export function isTrendForecast(modelVersion: string | null | undefined): boolean {
  return modelVersion != null && TREND_MODEL_VERSIONS.includes(modelVersion)
}


export const STALE_MS = 15 * 60_000

export function effectiveServerNow(
  snapshot: ViewerSnapshot,
  savedAt: number | null,
  clientNow = Date.now(),
): number {
  if (savedAt == null) return snapshot.serverTimeMs
  const elapsed = clientNow - savedAt
  if (elapsed < -5_000) {
    const newestReading = snapshot.currentGlucose ?? snapshot.glucoseHistory.at(-1)
    const readingExpiredAt = (newestReading?.measuredAtMs ?? snapshot.serverTimeMs) + STALE_MS + 1
    const forecastExpiredAt = (snapshot.forecast.points.at(-1)?.atMs ?? snapshot.serverTimeMs) + 1
    return Math.max(snapshot.serverTimeMs, readingExpiredAt, forecastExpiredAt)
  }
  return snapshot.serverTimeMs + Math.max(0, elapsed)
}

export function readingIsStaleAt(snapshot: ViewerSnapshot, serverNowMs: number): boolean {
  const newestReading = snapshot.currentGlucose ?? snapshot.glucoseHistory.at(-1)
  if (!newestReading) return true
  const age = serverNowMs - newestReading.measuredAtMs
  return newestReading.isStale === true || age < -5_000 || age > STALE_MS
}

export function forecastIsCurrentAt(snapshot: ViewerSnapshot, serverNowMs: number): boolean {
  if (snapshot.forecast.status === 'no_data' || snapshot.forecast.status === 'stale' || !snapshot.forecast.points.length) {
    return false
  }
  const anchor = snapshot.forecast.basedOnReadingAtMs
  const finalPoint = snapshot.forecast.points.at(-1)?.atMs
  if (anchor == null || finalPoint == null) return false
  const anchorAge = serverNowMs - anchor
  const maxAge = isTrendForecast(snapshot.forecast.modelVersion) ? 6 * 60_000 : STALE_MS
  return anchorAge >= 0 && anchorAge <= maxAge && finalPoint >= anchor && serverNowMs <= finalPoint
}

export function forecastIsCurrent(snapshot: ViewerSnapshot, savedAt: number | null, clientNow = Date.now()): boolean {
  return forecastIsCurrentAt(snapshot, effectiveServerNow(snapshot, savedAt, clientNow))
}

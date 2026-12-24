import { dateTime, mmol, relativeAge, trend } from '../format'
import { forecastHorizonLabel, forecastPresentationAt, isTrendForecast } from '../forecastPresentation'
import { LONG_TREND_MODEL_VERSION } from '../freshness'
import { smoothedCurrent } from '../glucoseFilter'
import type { RangeHours, ViewerSnapshot } from '../types'
import { GlucoseChart } from './GlucoseChart'
import { Icon } from './Icon'

interface DashboardProps {
  snapshot: ViewerSnapshot
  savedAt: number | null
  serverNowMs: number
  range: RangeHours
  onRangeChange: (range: RangeHours) => void
  showForecast?: boolean
  smoothGlucose?: boolean
}

function glucoseState(value: number, low: number, high: number) {
  if (value < low) return { label: 'Низкий', tone: 'low' }
  if (value > high) return { label: 'Высокий', tone: 'high' }
  return { label: 'В цели', tone: 'target' }
}

export function DashboardView({ snapshot, savedAt, serverNowMs, range, onRangeChange, showForecast = true, smoothGlucose = false }: DashboardProps) {
  const latest = snapshot.currentGlucose ?? snapshot.glucoseHistory.at(-1) ?? null
  const current = latest && smoothGlucose ? smoothedCurrent(snapshot.glucoseHistory, latest) : latest
  const readingTrend = current ? trend(current) : null
  const state = current
    ? glucoseState(current.glucoseMgDl, snapshot.targetRange.lowMgDl, snapshot.targetRange.highMgDl)
    : null
  const forecastPresentation = forecastPresentationAt(snapshot, serverNowMs, showForecast)
  const shortTrend = isTrendForecast(snapshot.forecast.modelVersion)
  const longTrend = snapshot.forecast.modelVersion === LONG_TREND_MODEL_VERSION
  const warningAt = (snapshot.forecast.basedOnReadingAtMs ?? 0) + 15 * 60_000
  const warningPoint = forecastPresentation.kind === 'ready'
    ? longTrend
      ? forecastPresentation.points.find((point) => point.atMs >= warningAt) ?? null
      : forecastPresentation.endpoint
    : null
  const forecastPoint = forecastPresentation.kind === 'ready' ? forecastPresentation.endpoint : null
  const forecastStart = forecastPresentation.kind === 'ready'
    ? snapshot.forecast.basedOnGlucoseMgDl ?? current?.glucoseMgDl ?? null
    : null
  const forecastDelta = forecastPoint && forecastStart != null
    ? forecastPoint.medianMgDl - forecastStart
    : 0
  const forecastDirection = forecastDelta > 9
    ? { arrow: '↗', label: 'рост' }
    : forecastDelta < -9
      ? { arrow: '↘', label: 'снижение' }
      : { arrow: '→', label: 'стабильно' }
  const trendWarning = shortTrend && state?.tone === 'target' && warningPoint
    ? warningPoint.medianMgDl < snapshot.targetRange.lowMgDl
      ? 'Возможен выход ниже цели'
      : warningPoint.medianMgDl > snapshot.targetRange.highMgDl
        ? 'Возможен выход выше цели'
        : null
    : null

  return (
    <div className="dashboard-screen">
      <h1 className="sr-only">Сахар</h1>
      <div className="dashboard-glance-row">
        <section className={`glucose-glance ${state?.tone ?? 'empty'}`} aria-labelledby="current-heading">
          <h2 id="current-heading" className="sr-only">Текущий сахар</h2>
          <span className="sr-only" role="status" aria-live="polite" aria-atomic="true">
            {current
              ? `Новое показание сахара: ${mmol(current.glucoseMgDl)} миллимоль на литр, ${readingTrend!.label}, измерено ${dateTime(current.measuredAtMs)}`
              : 'Новых показаний сахара нет'}
          </span>
          {current ? (
            <>
              <div className="glucose-glance-value">
                <strong>{mmol(current.glucoseMgDl)}</strong>
                <span className="trend-arrow" aria-label={readingTrend!.label}>{readingTrend!.arrow}</span>
                <span>ммоль/л</span>
              </div>
              <div className="glucose-glance-meta">
                <span className={`state-pill ${state!.tone}`}>{state!.label}</span>
                <time dateTime={new Date(current.measuredAtMs).toISOString()} title={dateTime(current.measuredAtMs)}>
                  {relativeAge(current.measuredAtMs, serverNowMs)}
                </time>
              </div>
            </>
          ) : (
            <div className="empty-current compact-empty">
              <Icon name="droplet" size={24} />
              <span>Нет данных</span>
            </div>
          )}
        </section>

        {forecastPoint && forecastPresentation.kind === 'ready' && (
          <div
            className="forecast-glance"
            aria-label={shortTrend
              ? `${longTrend ? 'Примерный прогноз на 6 часов' : 'Тренд на 15 минут'} от замера. ${mmol(forecastPoint.medianMgDl)} миллимоль на литр, ${forecastDirection.label}. Не для расчёта дозы.`
              : `Экспериментальный прогноз, не для расчёта дозы. Через ${forecastHorizonLabel(forecastPresentation.horizonMinutes)}: ${mmol(forecastPoint.medianMgDl)} миллимоль на литр, ${forecastDirection.label}, уверенность ${Math.round(forecastPresentation.confidence * 100)} процентов`}
          >
            <span>{longTrend ? 'Через 6 ч' : shortTrend ? 'Тренд на 15 мин' : 'Прогноз'}</span>
            <strong>{mmol(forecastPoint.medianMgDl)}</strong>
            <small><span aria-hidden="true">{forecastDirection.arrow}</span> {shortTrend ? forecastDirection.label : `${Math.round(forecastPresentation.confidence * 100)}%`}</small>
            {shortTrend ? trendWarning && <small>{trendWarning}</small> : (
              <small className="forecast-horizon">через {forecastHorizonLabel(forecastPresentation.horizonMinutes)}</small>
            )}
            <small className="forecast-safety">не для дозы</small>
          </div>
        )}
        {forecastPresentation.kind === 'pending' && (
          <div className="forecast-glance pending" aria-label={forecastPresentation.label}>
            <span>{forecastPresentation.label}</span>
          </div>
        )}
      </div>

      <div className="dashboard-chart-stage">
        <GlucoseChart snapshot={snapshot} savedAt={savedAt} serverNowMs={serverNowMs} range={range} onRangeChange={onRangeChange} showForecast={showForecast} smoothGlucose={smoothGlucose} />
      </div>
    </div>
  )
}

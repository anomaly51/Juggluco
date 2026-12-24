import { render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { normalizeSnapshot } from '../normalize'
import { rawSnapshot } from '../test/fixtures'
import { DashboardView } from './DashboardView'

describe('DashboardView freshness', () => {
  it('ticks the visible reading age locally without changing the live announcement', () => {
    const snapshot = normalizeSnapshot(rawSnapshot)
    const measuredAtMs = snapshot.currentGlucose!.measuredAtMs
    const props = {
      snapshot,
      savedAt: 123,
      range: 6 as const,
      onRangeChange: vi.fn(),
    }
    const { rerender } = render(<DashboardView {...props} serverNowMs={measuredAtMs + 5_000} />)
    const announcement = screen.getByRole('status').textContent

    expect(screen.getByText('только что')).toBeInTheDocument()

    rerender(<DashboardView {...props} serverNowMs={measuredAtMs + 35_000} />)

    expect(screen.getByText('35 сек назад')).toBeInTheDocument()
    expect(screen.getByRole('status')).toHaveTextContent(announcement!)
  })

  it('shows the ready endpoint with its explicit backend horizon and confidence', () => {
    const snapshot = normalizeSnapshot(rawSnapshot)
    render(
      <DashboardView
        snapshot={snapshot}
        savedAt={Date.now()}
        serverNowMs={rawSnapshot.server_time_ms}
        range={6}
        onRangeChange={vi.fn()}
      />,
    )

    expect(screen.getByText('через 2 ч')).toBeInTheDocument()
    expect(screen.getByText('не для дозы')).toBeInTheDocument()
    expect(screen.getByLabelText(/Экспериментальный прогноз, не для расчёта дозы.*Через 2 ч: 5,6 миллимоль на литр.*уверенность 76 процентов/))
      .toBeInTheDocument()
  })

  it('uses a compact pending card for a fresh cold start but hides stale forecast state', () => {
    const base = normalizeSnapshot(rawSnapshot)
    const coldStart = {
      ...base,
      forecast: { ...base.forecast, status: 'cold_start' },
    }
    const props = {
      savedAt: Date.now(),
      serverNowMs: rawSnapshot.server_time_ms,
      range: 6 as const,
      onRangeChange: vi.fn(),
    }
    const { rerender } = render(<DashboardView {...props} snapshot={coldStart} />)

    expect(screen.getByText('Прогноз ещё не готов')).toBeInTheDocument()
    expect(screen.queryByText('через 2 ч')).not.toBeInTheDocument()

    rerender(<DashboardView {...props} snapshot={{
      ...base,
      forecast: { ...base.forecast, status: 'stale' },
    }} />)
    expect(screen.queryByText('Прогноз ещё не готов')).not.toBeInTheDocument()
    expect(screen.queryByText('через 2 ч')).not.toBeInTheDocument()
  })

  it('shows the six-hour trend without a confidence figure', () => {
    const now = rawSnapshot.server_time_ms
    const base = normalizeSnapshot(rawSnapshot)
    const snapshot = {
      ...base,
      forecast: {
        ...base.forecast,
        status: 'ready',
        modelVersion: 'trend-360-v1',
        horizonMinutes: 360,
        confidence: 0,
        basedOnReadingAtMs: now,
        basedOnGlucoseMgDl: 120,
        points: Array.from({ length: 72 }, (_, index) => ({
          atMs: now + (index + 1) * 5 * 60_000,
          medianMgDl: 120 + 30 * Math.sin(index / 12),
          lowMgDl: 60,
          highMgDl: 200,
        })),
      },
    }
    const { container } = render(
      <DashboardView snapshot={snapshot} savedAt={Date.now()} serverNowMs={now} range={6} onRangeChange={vi.fn()} />,
    )
    expect(screen.getByText('Через 6 ч')).toBeInTheDocument()
    expect(screen.getByLabelText(/Примерный прогноз на 6 часов/)).toBeInTheDocument()
    const chart = container.querySelector('[data-forecast-horizon-minutes]')
    expect(chart).toHaveAttribute('data-forecast-horizon-minutes', '360')
    expect(chart).toHaveAttribute('data-future-window-minutes', '360')
    expect(container).not.toHaveTextContent('0%')
  })
})

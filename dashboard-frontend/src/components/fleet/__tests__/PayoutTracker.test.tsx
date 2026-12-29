import { describe, expect, it, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import PayoutTracker from '../PayoutTracker'
import { account, flatAccount } from './fixtures'

const NOW = Date.parse('2026-12-28T20:00:00Z')

describe('PayoutTracker eligibility rendering', () => {
  it('standard path: shows 5 x $150 checklist, not eligible until met', () => {
    render(<PayoutTracker account={account()} now={NOW} controlsLocked={false} onChanged={vi.fn()} />)
    expect(screen.getByText('Not eligible')).toBeInTheDocument()
    expect(screen.getByText('Winning days (net ≥ $150)')).toBeInTheDocument()
    expect(screen.getByText('3 / 5')).toBeInTheDocument()
    expect(screen.getByText(/Gross of commissions/)).toBeInTheDocument()
  })

  it('standard path: eligible with 5 days and a max request', () => {
    const a = account({ payout: { ...account().payout, winningDays: 5, eligible: true, maxRequest: 1_240 } })
    render(<PayoutTracker account={a} now={NOW} controlsLocked={false} onChanged={vi.fn()} />)
    expect(screen.getByText('Eligible')).toBeInTheDocument()
    expect(screen.getByText('5 / 5')).toBeInTheDocument()
    expect(screen.getByText('$1,240', { selector: '.fl-num--lg' })).toBeInTheDocument()
  })

  it('consistency path: shows 3 days + 40% rule and the ratio', () => {
    const b = flatAccount({
      payout: { winningDays: 2, tradedDays: 3, bestDay: 300, netSinceReset: 1_000, consistencyPct: 30, eligible: true, maxRequest: 500 },
    })
    render(<PayoutTracker account={b} now={NOW} controlsLocked={false} onChanged={vi.fn()} />)
    expect(screen.getByText('Eligible')).toBeInTheDocument()
    expect(screen.getByText('Best day ÷ net profit (max 40%)')).toBeInTheDocument()
    expect(screen.getByText('30%')).toBeInTheDocument()
    expect(screen.getByText('3 / 3')).toBeInTheDocument()
  })

  it('consistency path: over 40% is not met', () => {
    const b = flatAccount({
      payout: { winningDays: 1, tradedDays: 3, bestDay: 700, netSinceReset: 1_000, consistencyPct: 70, eligible: false, maxRequest: 0 },
    })
    render(<PayoutTracker account={b} now={NOW} controlsLocked={false} onChanged={vi.fn()} />)
    expect(screen.getByText('Not eligible')).toBeInTheDocument()
    expect(screen.getByText('70%')).toBeInTheDocument()
    expect(screen.getByText('Best day ÷ net profit (max 40%)').closest('li')).not.toHaveClass('is-done')
  })

  it('"Mark payout taken" is disabled when controls are locked (live.enabled=false)', () => {
    render(<PayoutTracker account={account()} now={NOW} controlsLocked onChanged={vi.fn()} />)
    expect(screen.getByRole('button', { name: /Mark payout taken/ })).toBeDisabled()
  })
})

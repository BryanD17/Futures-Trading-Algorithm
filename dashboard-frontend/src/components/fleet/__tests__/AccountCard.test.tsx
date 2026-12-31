import { describe, expect, it, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import AccountCard from '../AccountCard'
import { account } from './fixtures'
import type { AccountView } from '../../../types/fleet'

const NOW = Date.parse('2026-12-31T22:40:00Z')

function card(overrides: Partial<AccountView>) {
  return render(
    <AccountCard account={account(overrides)} now={NOW} controlsLocked={false} pausedForHedge={false} onAssign={vi.fn()} onChanged={vi.fn()} />,
  )
}

describe('AccountCard: trades made by hand', () => {
  it('shows what was made by hand, and that the numbers are after fees', () => {
    card({ phaseProfit: 1530.2, todayPnl: 1530.2, openPnl: 0, handToday: 1530.2, handTradesToday: 6, syncedAt: '2026-12-31T22:39:30Z' })
    expect(screen.getByText(/\+\$1,530\.20 by hand, 6 trades/)).toBeInTheDocument()
    expect(screen.getByText(/After fees · matched with TopstepX/)).toBeInTheDocument()
    expect(screen.queryByText(/Gross of commissions/)).not.toBeInTheDocument()
  })

  it('says nothing about hand trades when there are none or the engine is older', () => {
    card({})
    expect(screen.queryByText(/by hand/)).not.toBeInTheDocument()
    expect(screen.getByText(/Gross of commissions/)).toBeInTheDocument()
  })
})

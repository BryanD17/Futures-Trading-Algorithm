import { describe, expect, it } from 'vitest'
import {
  DEFAULT_WINDOWS,
  hhmmToMinutes,
  interlockConsequences,
  interlockLight,
  money,
  payoutChecklist,
  windowsAt,
} from '../fleetLogic'
import { account, flatAccount, hedgeEvent, hedgeStatus } from './fixtures'

const NOW = Date.parse('2026-12-28T20:00:00Z')
const minutesAgo = (m: number) => new Date(NOW - m * 60_000).toISOString()

describe('interlockLight (spec 7.1)', () => {
  it('is green when reconciled < 60 s and no block in the last hour', () => {
    expect(interlockLight(hedgeStatus({ ledgerAgeSeconds: 12 }), [], NOW)).toBe('green')
    const oldBlock = hedgeEvent({ at: minutesAgo(61) })
    expect(interlockLight(hedgeStatus({ ledgerAgeSeconds: 12, blocksToday: 0 }), [oldBlock], NOW)).toBe('green')
  })

  it('is amber when there are blocks today', () => {
    expect(interlockLight(hedgeStatus({ blocksToday: 1 }), [], NOW)).toBe('amber')
  })

  it('is amber when a block happened in the last hour even if the day counter is 0', () => {
    expect(interlockLight(hedgeStatus({ blocksToday: 0 }), [hedgeEvent({ at: minutesAgo(30) })], NOW)).toBe('amber')
  })

  it('is amber when the ledger is stale or not reconciled within 60 s', () => {
    expect(interlockLight(hedgeStatus({ stale: true, ledgerAgeSeconds: 185 }), [], NOW)).toBe('amber')
    expect(interlockLight(hedgeStatus({ ledgerAgeSeconds: 60 }), [], NOW)).toBe('amber')
  })

  it('is red when a hedge is detected or entries are paused for a hedge, whatever else', () => {
    expect(interlockLight(hedgeStatus({ detected: true }), [], NOW)).toBe('red')
    expect(interlockLight(hedgeStatus({ pausedForHedge: true, ledgerAgeSeconds: 2 }), [], NOW)).toBe('red')
    expect(interlockLight(hedgeStatus({ detected: true, stale: true, blocksToday: 4 }), [], NOW)).toBe('red')
  })

  it('is unknown without a status', () => {
    expect(interlockLight(null, [], NOW)).toBe('unknown')
  })
})

describe('operating windows', () => {
  it('reports MM live at 12:00 ET and nothing at 18:00 ET with the next TSS window', () => {
    const noon = windowsAt(hhmmToMinutes('12:00'), DEFAULT_WINDOWS)
    expect(noon.live.map((w) => w.strategy)).toEqual(['MM'])
    const evening = windowsAt(hhmmToMinutes('18:00'), DEFAULT_WINDOWS)
    expect(evening.live).toHaveLength(0)
    expect(evening.next?.window.label).toBe('ASIA_OPEN')
    expect(evening.next?.inMinutes).toBe(120)
  })

  it('ignores disabled windows (TSS London close off while MM runs)', () => {
    const londonClose = windowsAt(hhmmToMinutes('11:00'), DEFAULT_WINDOWS)
    expect(londonClose.live.map((w) => w.label)).toEqual(['Regular session'])
  })

  it('wraps to the next day for the next window', () => {
    const late = windowsAt(hhmmToMinutes('21:00'), DEFAULT_WINDOWS)
    expect(late.next?.window.label).toBe('LONDON_OPEN')
    expect(late.next?.inMinutes).toBe(6 * 60)
  })
})

describe('payoutChecklist', () => {
  it('standard path: 5 winning days of $150', () => {
    const items = payoutChecklist(account({ payout: { ...account().payout, winningDays: 5 } }))
    expect(items[0].value).toBe('5 / 5')
    expect(items[0].done).toBe(true)
  })

  it('consistency path: 3 days and best day <= 40%', () => {
    const ok = payoutChecklist(
      flatAccount({ payout: { winningDays: 2, tradedDays: 3, bestDay: 300, netSinceReset: 1000, consistencyPct: 30, eligible: true, maxRequest: 500 } }),
    )
    expect(ok.map((i) => i.done)).toEqual([true, true])
    const over = payoutChecklist(
      flatAccount({ payout: { winningDays: 2, tradedDays: 3, bestDay: 600, netSinceReset: 1000, consistencyPct: 60, eligible: false, maxRequest: 0 } }),
    )
    expect(over[1].done).toBe(false)
    expect(over[1].value).toBe('60%')
  })
})

describe('interlockConsequences', () => {
  it('names the other account and keeps London close off when MM is involved', () => {
    const lines = interlockConsequences([account(), flatAccount()], 'B', 'TSS')
    expect(lines.join(' ')).toMatch(/A \(MM\)/)
    expect(lines.join(' ')).toMatch(/London-close/)
  })
})

describe('money', () => {
  it('uses a true minus and optional sign', () => {
    expect(money(-1660, { signed: true })).toBe('−$1,660')
    expect(money(420, { signed: true })).toBe('+$420')
    expect(money(null)).toBe('—')
  })
})

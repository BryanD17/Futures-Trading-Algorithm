import { describe, expect, it } from 'vitest'
import { FleetMockState } from './fleetState'
import type { AccountView, FleetAccess, HedgeStatus } from '../src/types/fleet'

const q = (s = '') => new URLSearchParams(s)

describe('FleetMockState transitions', () => {
  it('refuses a strategy change on a non-flat account with 409 {reason}', () => {
    const st = new FleetMockState('normal')
    const res = st.handle('PATCH', '/api/accounts/A', q(), { strategy: 'TSS' })
    expect(res?.status).toBe(409)
    expect((res?.body as { reason: string }).reason).toMatch(/not flat/i)
  })

  it('accepts the same change after flatten and resets phase profit, logging it', () => {
    const st = new FleetMockState('normal')
    expect(st.handle('POST', '/api/accounts/A/flatten', q(), undefined)?.status).toBe(200)
    const res = st.handle('PATCH', '/api/accounts/A', q(), { strategy: 'TSS' })
    expect(res?.status).toBe(200)
    const view = res?.body as AccountView
    expect(view.strategy).toBe('TSS')
    expect(view.phaseProfit).toBe(0)
    expect(view.mode).toBe('SHADOW')
    const changes = st.handle('GET', '/api/changes', q('limit=5'), undefined)?.body as { after: Record<string, unknown> }[]
    expect(changes[0].after).toEqual({ strategy: 'TSS' })
  })

  it('path / class / paused changes never need a flat account', () => {
    const st = new FleetMockState('normal')
    expect(st.handle('PATCH', '/api/accounts/A', q(), { path: 'CONSISTENCY', accountClass: 'COMBINE', paused: true })?.status).toBe(200)
  })

  it('acknowledge clears pausedForHedge and detected, and appends an ACK event', () => {
    const st = new FleetMockState('hedge-detected')
    expect(st.hedgeStatus().pausedForHedge).toBe(true)
    const res = st.handle('POST', '/api/hedge/acknowledge', q(), undefined)
    const hs = res?.body as HedgeStatus
    expect(hs.pausedForHedge).toBe(false)
    expect(hs.detected).toBe(false)
    expect(hs.lastEvent?.kind).toBe('ACK')
    expect(st.accounts.every((a) => a.status !== 'PAUSED')).toBe(true)
  })

  it('payout-taken resets the tracker and sets the MLL floor to 0', () => {
    const st = new FleetMockState('normal')
    const before = st.accounts[0].balance
    const res = st.handle('POST', '/api/accounts/A/payout-taken', q(), { amount: 500 })
    const view = res?.body as AccountView
    expect(view.mllFloor).toBe(0)
    expect(view.balance).toBe(before - 500)
    expect(view.payout).toMatchObject({ winningDays: 0, tradedDays: 0, bestDay: 0, netSinceReset: 0, eligible: false })
    expect(st.handle('POST', '/api/accounts/A/payout-taken', q(), { amount: -1 })?.status).toBe(400)
  })

  it('stale scenario reports a stale ledger', () => {
    const st = new FleetMockState('stale')
    expect(st.hedgeStatus().stale).toBe(true)
    expect(st.hedgeStatus().ledgerAgeSeconds).toBeGreaterThan(60)
  })

  it('access: widening needs the typed account name (400 on mismatch), narrowing is one step', () => {
    const st = new FleetMockState('normal')
    st.handle('PATCH', '/api/accounts/B', q(), { accountClass: 'COMBINE' })
    expect((st.handle('GET', '/api/fleet/access', q(), undefined)?.body as FleetAccess).accountsAffected).toEqual(['B'])

    const bad = st.handle('PATCH', '/api/fleet/access', q(), { policy: 'SIMULATED', confirmAccountName: 'Practice A' })
    expect(bad?.status).toBe(400)
    expect((bad?.body as { reason: string }).reason).toMatch(/confirmAccountName/)

    const ok = st.handle('PATCH', '/api/fleet/access', q(), { policy: 'SIMULATED', confirmAccountName: 'practice b' })
    expect(ok?.status).toBe(200)
    expect(ok?.body as FleetAccess).toMatchObject({ policy: 'SIMULATED', effectiveAtRestart: true })

    const back = st.handle('PATCH', '/api/fleet/access', q(), { policy: 'PRACTICE' })
    expect(back?.body as FleetAccess).toMatchObject({ policy: 'PRACTICE', effectiveAtRestart: false })
  })

  it('every control answers 403 when live.enabled=false', () => {
    const st = new FleetMockState('normal', { liveEnabled: false })
    expect(st.handle('PATCH', '/api/accounts/B', q(), { paused: true })?.status).toBe(403)
    expect(st.handle('POST', '/api/hedge/acknowledge', q(), undefined)?.status).toBe(403)
    expect(st.handle('GET', '/api/accounts', q(), undefined)?.status).toBe(200)
  })

  it('unknown paths are not handled (the server answers 404)', () => {
    const st = new FleetMockState('normal')
    expect(st.handle('GET', '/api/lifecycle', q(), undefined)).toBeNull()
    st.serveStrategies = false
    expect(st.handle('GET', '/api/strategies/today', q(), undefined)?.status).toBe(404)
  })
})

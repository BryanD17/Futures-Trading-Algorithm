import type { AccountView, FleetAccess, HedgeEvent, HedgeStatus } from '../../../types/fleet'

/** Placeholder ids only (PRAC-V2-50K-A/B). No real account ids in fixtures. */
export function account(overrides: Partial<AccountView> = {}): AccountView {
  return {
    key: 'A',
    id: 'PRAC-V2-50K-A',
    displayName: 'Practice A',
    strategy: 'MM',
    mode: 'LIVE',
    phase: 'EVAL',
    path: 'STANDARD',
    accountClass: 'PRACTICE',
    enabled: true,
    paused: false,
    balance: 51_240,
    phaseProfit: 1_240,
    todayPnl: 312.5,
    openPnl: 87.5,
    mllFloor: 49_240,
    roomToMll: 2_000,
    dayLossRoom: 1_187.5,
    dayWinRoom: 1_187.5,
    position: { symbol: 'MNQ', side: 'LONG', qty: 5, avgPrice: 21_412.25, since: '2026-12-28T19:31:00Z' },
    workingOrders: 1,
    status: 'TRADING',
    payout: {
      winningDays: 3,
      tradedDays: 6,
      bestDay: 640,
      netSinceReset: 1_240,
      consistencyPct: null,
      eligible: false,
      maxRequest: 0,
    },
    lastDecision: { at: '2026-12-28T19:43:00Z', text: 'holding long' },
    ...overrides,
  }
}

export function flatAccount(overrides: Partial<AccountView> = {}): AccountView {
  return account({
    key: 'B',
    id: 'PRAC-V2-50K-B',
    displayName: 'Practice B',
    strategy: 'TSS',
    mode: 'SHADOW',
    path: 'CONSISTENCY',
    balance: 50_000,
    phaseProfit: 0,
    todayPnl: 0,
    openPnl: 0,
    mllFloor: 48_000,
    position: null,
    workingOrders: 0,
    status: 'FLAT',
    payout: { winningDays: 0, tradedDays: 0, bestDay: 0, netSinceReset: 0, consistencyPct: null, eligible: false, maxRequest: 0 },
    ...overrides,
  })
}

export function hedgeStatus(overrides: Partial<HedgeStatus> = {}): HedgeStatus {
  return {
    ledgerAgeSeconds: 4,
    stale: false,
    detected: false,
    pausedForHedge: false,
    positions: [],
    blocksToday: 0,
    lastEvent: null,
    ...overrides,
  }
}

export function hedgeEvent(overrides: Partial<HedgeEvent> = {}): HedgeEvent {
  return {
    at: '2026-12-28T19:00:00Z',
    kind: 'HEDGE_BLOCK',
    account: 'B',
    otherAccount: 'A',
    root: 'MNQ',
    side: 'SHORT',
    text: 'blocked',
    ...overrides,
  }
}

export function access(overrides: Partial<FleetAccess> = {}): FleetAccess {
  return { policy: 'PRACTICE', effectiveAtRestart: false, accountsAffected: [], ...overrides }
}

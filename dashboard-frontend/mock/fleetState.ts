/**
 * In-memory fleet backend used by `npm run dev:mock` and by the tests.
 * Pure TypeScript, no I/O: `FleetMockState.handle()` maps a request to a
 * response the way api-backend will, including the status codes the
 * dashboard has to cope with (409 not flat, 400 bad confirm name, 403 when
 * LIVE is off, 404 for feeds this build does not serve).
 *
 * Fixtures use the placeholder ids PRAC-V2-50K-A/B/C. No real account ids.
 */
import type {
  AccountClass,
  AccountPatch,
  AccountView,
  AccessPolicy,
  ChangeFields,
  ChangeLogEntry,
  FleetAccess,
  FleetAccessPatch,
  HedgeEvent,
  HedgeLedgerPosition,
  HedgeStatus,
  StrategyDay,
  StrategyKind,
} from '../src/types/fleet'

export type Scenario = 'normal' | 'hedge-detected' | 'stale'
export const SCENARIOS: Scenario[] = ['normal', 'hedge-detected', 'stale']

export interface MockResponse {
  status: number
  body: unknown
}

export interface MockOptions {
  /** Mirrors live.enabled; false makes every control answer 403 like ControlController. */
  liveEnabled?: boolean
  /** Fixed clock for deterministic tests; defaults to Date.now(). */
  now?: () => number
}

const SIMULATED_CLASSES: AccountClass[] = ['COMBINE', 'XFA']

type EngineStatus = 'RUNNING' | 'PAUSED' | 'STOPPED'

function iso(ms: number): string {
  return new Date(ms).toISOString()
}

function minutesAgo(now: number, min: number): string {
  return iso(now - min * 60_000)
}

function clone<T>(v: T): T {
  return JSON.parse(JSON.stringify(v)) as T
}

function baseAccounts(now: number): AccountView[] {
  const a: AccountView = {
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
    position: { symbol: 'MNQ', side: 'LONG', qty: 5, avgPrice: 21_412.25, since: minutesAgo(now, 14) },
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
    lastDecision: { at: minutesAgo(now, 2), text: 'MM 14:00 half-hour: holding long, trail at 21,398' },
  }
  const b: AccountView = {
    key: 'B',
    id: 'PRAC-V2-50K-B',
    displayName: 'Practice B',
    strategy: 'TSS',
    mode: 'SHADOW',
    phase: 'EVAL',
    path: 'CONSISTENCY',
    accountClass: 'PRACTICE',
    enabled: true,
    paused: false,
    balance: 50_000,
    phaseProfit: 0,
    todayPnl: 0,
    openPnl: 0,
    mllFloor: 48_000,
    roomToMll: 2_000,
    dayLossRoom: null,
    dayWinRoom: 1_500,
    position: null,
    workingOrders: 0,
    status: 'FLAT',
    payout: {
      winningDays: 0,
      tradedDays: 0,
      bestDay: 0,
      netSinceReset: 0,
      consistencyPct: null,
      eligible: false,
      maxRequest: 0,
    },
    lastDecision: { at: minutesAgo(now, 41), text: 'TSS shadow: ASIA_OPEN leg 2 skipped, direction flat' },
  }
  return [a, b]
}

/** An account under the same login that the engine does not trade (hand trading). */
const MANUAL_ACCOUNT = { id: 'PRAC-V2-50K-C', displayName: 'Practice C (manual)' }

function baseEvents(now: number): HedgeEvent[] {
  return [
    {
      at: minutesAgo(now, 95),
      kind: 'SAME_SIDE',
      account: 'A',
      otherAccount: 'B',
      root: 'MNQ',
      side: 'LONG',
      text: 'A long MNQ while B long MNQ: same side, allowed',
    },
    {
      at: minutesAgo(now, 52),
      kind: 'HEDGE_BLOCK',
      account: 'B',
      otherAccount: 'A',
      root: 'MNQ',
      side: 'SHORT',
      text: 'TSS leg SHORT MNQ blocked: would hedge against A (LONG 5 MNQ)',
    },
  ]
}

function strategyDays(now: number): StrategyDay[] {
  return [
    {
      strategy: 'MM',
      accounts: ['A'],
      windows: [{ label: 'Regular session', startEt: '10:00', endEt: '15:30', enabled: true }],
      decisions: [
        { at: minutesAgo(now, 182), text: 'Momentum up, OTE tag 21,388: entered LONG 5', account: 'A' },
        { at: minutesAgo(now, 2), text: 'Holding long, trail at 21,398', account: 'A' },
      ],
      legs: [
        {
          at: minutesAgo(now, 182),
          account: 'A',
          window: '11:00',
          side: 'LONG',
          qty: 5,
          entry: 21_388.5,
          exit: null,
          pnl: 87.5,
          outcome: 'OPEN',
          shadow: false,
          note: 'bracket live, stop 21,361.0 target 21,443.5',
        },
      ],
      asOf: iso(now),
    },
    {
      strategy: 'TSS',
      accounts: ['B'],
      windows: [
        { label: 'ASIA_OPEN', startEt: '20:00', endEt: '20:45', enabled: true },
        { label: 'LONDON_OPEN', startEt: '03:00', endEt: '03:45', enabled: true },
        { label: 'LONDON_CLOSE', startEt: '10:45', endEt: '11:15', enabled: false },
      ],
      decisions: [
        { at: minutesAgo(now, 52), text: 'LONDON_OPEN leg 1: SHORT blocked by interlock', account: 'B' },
        { at: minutesAgo(now, 41), text: 'LONDON_OPEN leg 2: direction flat, skipped', account: 'B' },
      ],
      legs: [
        {
          at: minutesAgo(now, 1_020),
          account: 'B',
          window: 'ASIA_OPEN',
          side: 'LONG',
          qty: 20,
          entry: 21_301.0,
          exit: 21_311.5,
          pnl: 420,
          outcome: 'TARGET',
          shadow: true,
          note: 'shadow fill, target in 7 min',
        },
        {
          at: minutesAgo(now, 1_005),
          account: 'B',
          window: 'ASIA_OPEN',
          side: 'LONG',
          qty: 20,
          entry: 21_318.0,
          exit: 21_276.5,
          pnl: -1_660,
          outcome: 'STOP',
          shadow: true,
          note: 'shadow fill, stop and target in one candle counts as stop',
        },
        {
          at: minutesAgo(now, 52),
          account: 'B',
          window: 'LONDON_OPEN',
          side: 'SHORT',
          qty: 20,
          entry: null,
          exit: null,
          pnl: null,
          outcome: 'BLOCKED',
          shadow: true,
          note: 'would hedge against A',
        },
        {
          at: minutesAgo(now, 41),
          account: 'B',
          window: 'LONDON_OPEN',
          side: null,
          qty: 0,
          entry: null,
          exit: null,
          pnl: null,
          outcome: 'SKIPPED',
          shadow: true,
          note: 'direction flat',
        },
      ],
      asOf: iso(now),
    },
  ]
}

export class FleetMockState {
  scenario: Scenario = 'normal'
  accounts: AccountView[] = []
  events: HedgeEvent[] = []
  changes: ChangeLogEntry[] = []
  manualPosition: HedgeLedgerPosition | null = null
  ledgerAgeSeconds = 4
  detected = false
  pausedForHedge = false
  engineStatus: EngineStatus = 'RUNNING'
  policy: AccessPolicy = 'PRACTICE'
  policyWrittenWhileRunning = false
  serveStrategies = true
  private readonly liveEnabled: boolean
  private readonly now: () => number
  private lastTick: number

  constructor(scenario: Scenario = 'normal', opts: MockOptions = {}) {
    this.liveEnabled = opts.liveEnabled ?? true
    this.now = opts.now ?? (() => Date.now())
    this.lastTick = this.now()
    this.reset(scenario)
  }

  reset(scenario: Scenario): void {
    const now = this.now()
    this.scenario = scenario
    this.accounts = baseAccounts(now)
    this.events = baseEvents(now)
    this.changes = [
      {
        at: minutesAgo(now, 300),
        who: 'dashboard',
        account: 'B',
        before: { strategy: 'NONE' },
        after: { strategy: 'TSS' },
      },
    ]
    this.manualPosition = null
    this.ledgerAgeSeconds = 4
    this.detected = false
    this.pausedForHedge = false
    this.engineStatus = 'RUNNING'
    this.policy = 'PRACTICE'
    this.policyWrittenWhileRunning = false
    this.lastTick = now

    if (scenario === 'hedge-detected') {
      // A manual SHORT on the unmanaged account against A's LONG: the engine
      // auto-flattened A and paused every account until acknowledged.
      this.manualPosition = { accountId: MANUAL_ACCOUNT.id, managed: false, root: 'MNQ', side: 'SHORT', qty: 2 }
      const a = this.accounts[0]
      a.todayPnl += a.openPnl
      a.openPnl = 0
      a.position = null
      a.workingOrders = 0
      a.status = 'PAUSED'
      a.lastDecision = { at: minutesAgo(now, 1), text: 'HEDGE_DETECTED: flattened LONG 5 MNQ, entries paused' }
      this.accounts[1].status = 'PAUSED'
      this.detected = true
      this.pausedForHedge = true
      this.events.push(
        {
          at: minutesAgo(now, 1),
          kind: 'HEDGE_DETECTED',
          account: 'A',
          otherAccount: MANUAL_ACCOUNT.id,
          root: 'MNQ',
          side: 'LONG',
          text: `Opposing MNQ positions: A LONG 5 vs ${MANUAL_ACCOUNT.id} SHORT 2 (manual)`,
        },
        {
          at: minutesAgo(now, 1),
          kind: 'AUTO_FLATTEN',
          account: 'A',
          otherAccount: null,
          root: 'MNQ',
          side: 'LONG',
          text: 'Auto-flattened A: sold 5 MNQ at market',
        },
      )
    }
    if (scenario === 'stale') {
      this.ledgerAgeSeconds = 185
      this.events.push({
        at: minutesAgo(now, 1),
        kind: 'STALE',
        account: 'A',
        otherAccount: null,
        root: 'MNQ',
        side: 'LONG',
        text: 'Entry blocked: ledger not reconciled for 185 s (limit 60 s)',
      })
    }
  }

  /** Advance the clock: the ledger ages (unless stale, where it keeps ageing) and open P&L breathes. */
  tick(): void {
    const now = this.now()
    const dt = (now - this.lastTick) / 1000
    this.lastTick = now
    if (this.scenario === 'stale') {
      this.ledgerAgeSeconds += dt
    } else {
      this.ledgerAgeSeconds = (this.ledgerAgeSeconds + dt) % 30
    }
    for (const acct of this.accounts) {
      if (acct.position && this.engineStatus === 'RUNNING') {
        const wobble = Math.sin(now / 7000) * 12.5
        acct.openPnl = Math.round((87.5 + wobble) * 4) / 4
      }
    }
  }

  // ---- views ----------------------------------------------------------------

  hedgeStatus(): HedgeStatus {
    const positions: HedgeLedgerPosition[] = this.accounts
      .filter((a) => a.position)
      .map((a) => ({
        accountId: a.id,
        managed: true,
        root: a.position!.symbol,
        side: a.position!.side,
        qty: a.position!.qty,
      }))
    if (this.manualPosition) positions.push(this.manualPosition)
    const today = new Date(this.now()).toISOString().slice(0, 10)
    const blocksToday = this.events.filter(
      (e) => e.kind === 'HEDGE_BLOCK' && e.at.slice(0, 10) === today,
    ).length
    return {
      ledgerAgeSeconds: Math.round(this.ledgerAgeSeconds),
      stale: this.ledgerAgeSeconds > 60,
      detected: this.detected,
      pausedForHedge: this.pausedForHedge,
      positions,
      blocksToday,
      lastEvent: this.events.length ? this.events[this.events.length - 1] : null,
      settings: { groups: [['MNQ', 'NQ'], ['MES', 'ES']], reconcileSeconds: 30, autoFlatten: true },
    }
  }

  access(): FleetAccess {
    return {
      policy: this.policy,
      effectiveAtRestart: this.policy === 'SIMULATED' && this.policyWrittenWhileRunning,
      accountsAffected: this.accounts
        .filter((a) => SIMULATED_CLASSES.includes(a.accountClass))
        .map((a) => a.key),
    }
  }

  status(): Record<string, unknown> {
    return {
      status: this.engineStatus,
      mode: this.engineStatus === 'STOPPED' ? 'STOPPED' : 'LIVE',
      liveEnabled: this.liveEnabled,
      timestamp: iso(this.now()),
      version: 'mock-v8',
    }
  }

  /** The /ws/stream tick frame: legacy fields plus the two V8 payloads. */
  frame(): Record<string, unknown> {
    const a = this.accounts[0]
    return {
      type: 'account_update',
      timestamp: this.now(),
      balance: a.balance,
      equity: a.balance + a.openPnl,
      realizedPnL: a.todayPnl,
      unrealizedPnL: a.openPnl,
      dailyPnL: a.todayPnl + a.openPnl,
      openPositions: this.accounts.filter((x) => x.position).length,
      mode: this.engineStatus === 'STOPPED' ? 'STOPPED' : 'LIVE',
      running: this.engineStatus !== 'STOPPED',
      paused: this.engineStatus === 'PAUSED',
      inGoodStanding: true,
      remainingDailyLoss: a.dayLossRoom ?? 0,
      remainingDrawdown: a.roomToMll,
      accounts: clone(this.accounts),
      hedge: this.hedgeStatus(),
    }
  }

  // ---- request routing ------------------------------------------------------

  /** Returns null when the path is not a mock endpoint (let Vite 404 it). */
  handle(method: string, path: string, query: URLSearchParams, body: unknown): MockResponse | null {
    const m = method.toUpperCase()
    const clean = path.replace(/\/+$/, '')

    if (m === 'GET' && clean === '/api/status') return ok(this.status())
    if (m === 'GET' && clean === '/api/accounts') return ok(this.accounts)
    if (m === 'GET' && clean === '/api/hedge/status') return ok(this.hedgeStatus())
    if (m === 'GET' && clean === '/api/hedge/events') return ok(tail(this.events, query.get('limit')))
    if (m === 'GET' && clean === '/api/changes') return ok(tail(this.changes, query.get('limit')))
    if (m === 'GET' && clean === '/api/fleet/access') return ok(this.access())
    if (m === 'GET' && clean === '/api/strategies/today') {
      return this.serveStrategies ? ok(strategyDays(this.now())) : notFound('/api/strategies/today')
    }

    const one = clean.match(/^\/api\/accounts\/([^/]+)$/)
    if (one) {
      const acct = this.find(one[1])
      if (!acct) return notFound(`account ${one[1]}`)
      if (m === 'GET') return ok(acct)
      if (m === 'PATCH') return this.guard(() => this.patchAccount(acct, asPatch(body)))
    }
    const action = clean.match(/^\/api\/accounts\/([^/]+)\/(flatten|payout-taken)$/)
    if (action && m === 'POST') {
      const acct = this.find(action[1])
      if (!acct) return notFound(`account ${action[1]}`)
      if (action[2] === 'flatten') return this.guard(() => this.flatten(acct))
      return this.guard(() => this.payoutTaken(acct, body))
    }
    if (m === 'POST' && clean === '/api/hedge/acknowledge') return this.guard(() => this.acknowledge())
    if (m === 'PATCH' && clean === '/api/fleet/access') {
      return this.guard(() => this.patchAccess(body as FleetAccessPatch))
    }
    if (m === 'POST' && clean === '/api/control/killswitch') return this.guard(() => this.killSwitch())
    if (m === 'POST' && clean === '/api/control/stop') return this.guard(() => this.setEngine('STOPPED'))
    if (m === 'POST' && clean === '/api/control/pause') return this.guard(() => this.setEngine('PAUSED'))
    if (m === 'POST' && clean === '/api/control/resume') return this.guard(() => this.setEngine('RUNNING'))
    if (m === 'POST' && clean === '/api/control/start') return this.guard(() => this.start())
    return null
  }

  // ---- transitions ------------------------------------------------------------

  private guard(fn: () => MockResponse): MockResponse {
    if (!this.liveEnabled) {
      return { status: 403, body: { status: 'ERROR', message: 'Topstep LIVE is off (live.enabled=false)' } }
    }
    return fn()
  }

  private find(key: string): AccountView | undefined {
    return this.accounts.find((a) => a.key === key)
  }

  private log(account: string, before: ChangeFields, after: ChangeFields): void {
    this.changes.push({ at: iso(this.now()), who: 'dashboard', account, before, after })
  }

  private isFlat(acct: AccountView): boolean {
    return acct.position === null && acct.workingOrders === 0
  }

  patchAccount(acct: AccountView, patch: AccountPatch): MockResponse {
    const needsFlat =
      (patch.strategy !== undefined && patch.strategy !== acct.strategy) ||
      (patch.phase !== undefined && patch.phase !== acct.phase)
    if (needsFlat && !this.isFlat(acct)) {
      const pos = acct.position ? `${acct.position.side} ${acct.position.qty} ${acct.position.symbol}` : 'no position'
      return {
        status: 409,
        body: {
          reason: `Account ${acct.key} is not flat: ${pos}, ${acct.workingOrders} working order(s). Flatten first.`,
        },
      }
    }
    if (patch.strategy && !(['MM', 'TSS', 'NONE'] as StrategyKind[]).includes(patch.strategy)) {
      return { status: 400, body: { reason: `Unknown strategy ${String(patch.strategy)}` } }
    }
    // A COMBINE/XFA class under the PRACTICE policy is accepted: the class is
    // informational until the access switch widens the policy (spec 2.5).
    const before: ChangeFields = {}
    const after: AccountPatch = {}
    for (const k of Object.keys(patch) as (keyof AccountPatch)[]) {
      const next = patch[k]
      if (next === undefined || next === acct[k]) continue
      before[k] = acct[k]
      ;(after as Record<string, unknown>)[k] = next
    }
    if (Object.keys(after).length === 0) return ok(acct)

    if (after.strategy !== undefined) {
      acct.strategy = after.strategy
      acct.phaseProfit = 0
      acct.mode = after.strategy === 'TSS' ? 'SHADOW' : 'LIVE'
      acct.lastDecision = { at: iso(this.now()), text: `Strategy switched to ${after.strategy}; fresh state file` }
    }
    if (after.phase !== undefined) {
      acct.phase = after.phase
      acct.phaseProfit = 0
    }
    if (after.path !== undefined) acct.path = after.path
    if (after.accountClass !== undefined) acct.accountClass = after.accountClass
    if (after.enabled !== undefined) acct.enabled = after.enabled
    if (after.paused !== undefined) acct.paused = after.paused
    this.refreshStatus(acct)
    this.log(acct.key, before, after as ChangeFields)
    return ok(acct)
  }

  private refreshStatus(acct: AccountView): void {
    if (!acct.enabled) acct.status = 'DISABLED'
    else if (acct.paused || this.pausedForHedge) acct.status = 'PAUSED'
    else if (acct.strategy === 'NONE') acct.status = 'FLAT'
    else if (acct.position) acct.status = 'TRADING'
    else acct.status = 'FLAT'
  }

  flatten(acct: AccountView): MockResponse {
    if (acct.position) {
      acct.todayPnl = Math.round((acct.todayPnl + acct.openPnl) * 100) / 100
      acct.balance = Math.round((acct.balance + acct.openPnl) * 100) / 100
      acct.openPnl = 0
      acct.position = null
    }
    acct.workingOrders = 0
    acct.lastDecision = { at: iso(this.now()), text: 'Flattened from dashboard' }
    this.refreshStatus(acct)
    return ok(acct)
  }

  payoutTaken(acct: AccountView, body: unknown): MockResponse {
    const amount = Number((body as { amount?: unknown } | null)?.amount)
    if (!Number.isFinite(amount) || amount <= 0) {
      return { status: 400, body: { reason: 'amount must be a positive number' } }
    }
    const previousFloor = acct.mllFloor
    acct.balance = Math.round((acct.balance - amount) * 100) / 100
    acct.mllFloor = 0
    acct.roomToMll = acct.balance
    acct.payout = {
      winningDays: 0,
      tradedDays: 0,
      bestDay: 0,
      netSinceReset: 0,
      consistencyPct: null,
      eligible: false,
      maxRequest: 0,
    }
    this.log(acct.key, { payout: null, mllFloor: previousFloor }, { payout: amount, mllFloor: 0 })
    acct.lastDecision = { at: iso(this.now()), text: `Payout of $${amount} marked taken; tracker reset, MLL floor $0` }
    return ok(acct)
  }

  acknowledge(): MockResponse {
    this.detected = false
    this.pausedForHedge = false
    this.events.push({
      at: iso(this.now()),
      kind: 'ACK',
      account: 'A',
      otherAccount: null,
      root: 'MNQ',
      side: '',
      text: 'Operator acknowledged HEDGE_DETECTED; new entries allowed',
    })
    for (const acct of this.accounts) this.refreshStatus(acct)
    return ok(this.hedgeStatus())
  }

  patchAccess(patch: FleetAccessPatch | null | undefined): MockResponse {
    const policy = patch?.policy
    if (policy !== 'PRACTICE' && policy !== 'SIMULATED') {
      return { status: 400, body: { reason: 'policy must be PRACTICE or SIMULATED' } }
    }
    if (policy === 'PRACTICE') {
      if (this.policy !== 'PRACTICE') this.log('fleet', { policy: this.policy }, { policy: 'PRACTICE' })
      this.policy = 'PRACTICE'
      this.policyWrittenWhileRunning = false
      return ok(this.access())
    }
    const affected = this.access().accountsAffected
    const candidates = (affected.length ? this.accounts.filter((a) => affected.includes(a.key)) : this.accounts)
      .flatMap((a) => [a.displayName, a.id])
    const typed = (patch?.confirmAccountName ?? '').trim()
    if (!typed || !candidates.some((c) => c.toLowerCase() === typed.toLowerCase())) {
      return {
        status: 400,
        body: { reason: `confirmAccountName does not match an affected account (${candidates.join(', ')})` },
      }
    }
    const previous = this.policy
    this.policy = 'SIMULATED'
    this.policyWrittenWhileRunning = this.engineStatus !== 'STOPPED'
    this.log('fleet', { policy: previous }, { policy: 'SIMULATED', confirmedBy: typed })
    return ok(this.access())
  }

  killSwitch(): MockResponse {
    for (const acct of this.accounts) {
      this.flatten(acct)
      acct.paused = true
      this.refreshStatus(acct)
    }
    this.engineStatus = 'STOPPED'
    return ok({ status: 'KILLED', message: 'Kill switch: all accounts flattened, engine stopped' })
  }

  private setEngine(next: EngineStatus): MockResponse {
    this.engineStatus = next
    return ok({ status: next, message: `Engine ${next.toLowerCase()}` })
  }

  private start(): MockResponse {
    this.engineStatus = 'RUNNING'
    this.policyWrittenWhileRunning = false
    return ok({ status: 'STARTED', mode: 'LIVE', message: 'Engine started' })
  }
}

function ok(body: unknown): MockResponse {
  return { status: 200, body: clone(body) }
}

function notFound(what: string): MockResponse {
  return { status: 404, body: { reason: `Not found: ${what}` } }
}

function tail<T>(list: T[], limit: string | null): T[] {
  const n = Number(limit)
  const slice = Number.isFinite(n) && n > 0 ? list.slice(-n) : list.slice()
  return slice.reverse()
}

function asPatch(body: unknown): AccountPatch {
  if (!body || typeof body !== 'object') return {}
  const b = body as Record<string, unknown>
  const out: AccountPatch = {}
  if (typeof b.strategy === 'string') out.strategy = b.strategy as StrategyKind
  if (typeof b.phase === 'string') out.phase = b.phase as AccountPatch['phase']
  if (typeof b.path === 'string') out.path = b.path as AccountPatch['path']
  if (typeof b.accountClass === 'string') out.accountClass = b.accountClass as AccountClass
  if (typeof b.enabled === 'boolean') out.enabled = b.enabled
  if (typeof b.paused === 'boolean') out.paused = b.paused
  return out
}

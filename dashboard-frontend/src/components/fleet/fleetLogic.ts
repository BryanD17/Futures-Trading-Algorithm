/**
 * Pure rules behind the fleet view. No React, no I/O: everything here is unit
 * tested directly (fleetLogic.test.ts) and the components stay thin.
 */
import type {
  AccountView,
  HedgeEvent,
  HedgeStatus,
  PayoutPath,
  StrategyDay,
  StrategyKind,
} from '../../types/fleet'

// ---- constants from the spec --------------------------------------------------

export const PHASE_TARGET = 3_000
export const STANDARD_WIN_DAY = 150
export const STANDARD_DAYS_NEEDED = 5
export const CONSISTENCY_DAYS_NEEDED = 3
export const CONSISTENCY_MAX_PCT = 40
/** Spec 7.1: green needs a reconcile younger than this. */
export const RECONCILE_FRESH_SECONDS = 60
export const BLOCK_LOOKBACK_MS = 60 * 60 * 1000

export const ET = 'America/New_York'
export const CT = 'America/Chicago'

export interface OperatingWindow {
  strategy: Exclude<StrategyKind, 'NONE'>
  label: string
  startEt: string
  endEt: string
  enabled: boolean
}

/** Spec 3.4 defaults; the strategy feed overrides them when present. */
export const DEFAULT_WINDOWS: OperatingWindow[] = [
  { strategy: 'MM', label: 'Regular session', startEt: '10:00', endEt: '15:30', enabled: true },
  { strategy: 'TSS', label: 'ASIA_OPEN', startEt: '20:00', endEt: '20:45', enabled: true },
  { strategy: 'TSS', label: 'LONDON_OPEN', startEt: '03:00', endEt: '03:45', enabled: true },
  { strategy: 'TSS', label: 'LONDON_CLOSE', startEt: '10:45', endEt: '11:15', enabled: false },
]

// ---- interlock light -----------------------------------------------------------

export type InterlockLight = 'green' | 'amber' | 'red' | 'unknown'

/**
 * Spec 7.1: green = reconciled < 60 s and no block in the last hour;
 * amber = blocks today (or a block in the last hour, or a stale ledger);
 * red = hedge detected / paused for hedge. Unknown when the status is missing.
 */
export function interlockLight(
  status: HedgeStatus | null | undefined,
  events: readonly HedgeEvent[],
  nowMs: number,
): InterlockLight {
  if (!status) return 'unknown'
  if (status.detected || status.pausedForHedge) return 'red'
  const recentBlock = events.some(
    (e) => e.kind === 'HEDGE_BLOCK' && nowMs - Date.parse(e.at) <= BLOCK_LOOKBACK_MS,
  )
  if (status.stale || (status.ledgerAgeSeconds ?? Infinity) >= RECONCILE_FRESH_SECONDS) return 'amber'
  if (status.blocksToday > 0 || recentBlock) return 'amber'
  return 'green'
}

/** "12 s" for an age, "never reconciled" before the first reconcile (the engine sends null then). */
export function ledgerAge(seconds: number | null | undefined): string {
  return seconds == null ? 'never reconciled' : `${Math.round(seconds)} s`
}

export function interlockLabel(light: InterlockLight, status: HedgeStatus | null | undefined): string {
  switch (light) {
    case 'red':
      return status?.pausedForHedge ? 'Hedge detected, entries paused' : 'Hedge detected'
    case 'amber':
      if (status?.stale) return `Ledger stale (${ledgerAge(status.ledgerAgeSeconds)})`
      return `${status?.blocksToday ?? 0} block${status?.blocksToday === 1 ? '' : 's'} today`
    case 'green':
      return 'Reconciled, no blocks'
    default:
      return 'Interlock status unknown'
  }
}

// ---- clocks and operating windows -----------------------------------------------

export interface ZonedTime {
  /** "14:05:09" */
  time: string
  /** Minutes since midnight in that zone. */
  minutes: number
  weekday: number
  /** "Mon" */
  weekdayLabel: string
}

const partsCache = new Map<string, Intl.DateTimeFormat>()

function formatter(zone: string): Intl.DateTimeFormat {
  let f = partsCache.get(zone)
  if (!f) {
    f = new Intl.DateTimeFormat('en-US', {
      timeZone: zone,
      hour12: false,
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      weekday: 'short',
    })
    partsCache.set(zone, f)
  }
  return f
}

const WEEKDAYS = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat']

export function zonedTime(date: Date, zone: string): ZonedTime {
  const parts = formatter(zone).formatToParts(date)
  const get = (t: Intl.DateTimeFormatPartTypes) => parts.find((p) => p.type === t)?.value ?? '00'
  // Some engines print "24" for midnight with hour12:false.
  const hh = Number(get('hour')) % 24
  const mm = Number(get('minute'))
  const ss = Number(get('second'))
  const weekdayLabel = get('weekday')
  const weekday = Math.max(0, WEEKDAYS.indexOf(weekdayLabel))
  return {
    time: `${pad(hh)}:${pad(mm)}:${pad(ss)}`,
    minutes: hh * 60 + mm,
    weekday,
    weekdayLabel,
  }
}

function pad(n: number): string {
  return n < 10 ? `0${n}` : String(n)
}

export function hhmmToMinutes(hhmm: string): number {
  const [h, m] = hhmm.split(':').map(Number)
  return h * 60 + m
}

export function windowsFrom(days: readonly StrategyDay[] | null | undefined): OperatingWindow[] {
  if (!days || days.length === 0) return DEFAULT_WINDOWS
  const out: OperatingWindow[] = []
  for (const d of days) {
    for (const w of d.windows) out.push({ strategy: d.strategy, ...w })
  }
  return out.length ? out : DEFAULT_WINDOWS
}

export interface WindowNow {
  live: OperatingWindow[]
  /** Next enabled window to open after now (same day or wrap), with minutes until. */
  next: { window: OperatingWindow; inMinutes: number } | null
}

/** Which operating windows are open at an ET minute-of-day. Weekend is not modelled: the engine owns that. */
export function windowsAt(etMinutes: number, windows: readonly OperatingWindow[]): WindowNow {
  const enabled = windows.filter((w) => w.enabled)
  const live = enabled.filter((w) => {
    const s = hhmmToMinutes(w.startEt)
    const e = hhmmToMinutes(w.endEt)
    return etMinutes >= s && etMinutes < e
  })
  let next: WindowNow['next'] = null
  for (const w of enabled) {
    const s = hhmmToMinutes(w.startEt)
    const delta = s > etMinutes ? s - etMinutes : s + 24 * 60 - etMinutes
    if (delta > 0 && (!next || delta < next.inMinutes)) next = { window: w, inMinutes: delta }
  }
  return { live, next }
}

// ---- payout tracker ---------------------------------------------------------------

export interface ChecklistItem {
  label: string
  /** Progress text, e.g. "3 / 5" or "28% (max 40%)". */
  value: string
  done: boolean
  /** 0..1 for the progress bar. */
  fraction: number
}

export function payoutChecklist(acct: AccountView): ChecklistItem[] {
  const p = acct.payout
  if (acct.path === 'STANDARD') {
    return [
      {
        label: `Winning days (net ≥ $${STANDARD_WIN_DAY})`,
        value: `${p.winningDays} / ${STANDARD_DAYS_NEEDED}`,
        done: p.winningDays >= STANDARD_DAYS_NEEDED,
        fraction: clamp01(p.winningDays / STANDARD_DAYS_NEEDED),
      },
      {
        label: 'Net since last payout',
        value: money(p.netSinceReset),
        done: p.netSinceReset > 0,
        fraction: p.netSinceReset > 0 ? 1 : 0,
      },
    ]
  }
  const pct = p.consistencyPct
  return [
    {
      label: 'Traded days',
      value: `${p.tradedDays} / ${CONSISTENCY_DAYS_NEEDED}`,
      done: p.tradedDays >= CONSISTENCY_DAYS_NEEDED,
      fraction: clamp01(p.tradedDays / CONSISTENCY_DAYS_NEEDED),
    },
    {
      label: `Best day ÷ net profit (max ${CONSISTENCY_MAX_PCT}%)`,
      value: pct === null ? 'n/a (no net profit)' : `${pct.toFixed(0)}%`,
      done: pct !== null && pct <= CONSISTENCY_MAX_PCT,
      // Fraction grows as the ratio falls toward the cap; 0 when over it.
      fraction: pct === null ? 0 : pct <= CONSISTENCY_MAX_PCT ? 1 : clamp01(CONSISTENCY_MAX_PCT / pct),
    },
  ]
}

export function pathLabel(path: PayoutPath): string {
  return path === 'STANDARD' ? 'Standard' : 'Consistency'
}

// ---- phase / limits -------------------------------------------------------------------

export function phaseProgress(acct: AccountView): number {
  return clamp01(acct.phaseProfit / PHASE_TARGET)
}

export function isFlat(acct: AccountView): boolean {
  return acct.position === null && acct.workingOrders === 0
}

export function notFlatReason(acct: AccountView): string | null {
  if (isFlat(acct)) return null
  const pos = acct.position ? `${acct.position.side} ${acct.position.qty} ${acct.position.symbol}` : 'no position'
  const orders = acct.workingOrders === 1 ? '1 working order' : `${acct.workingOrders} working orders`
  return `${pos}, ${orders}`
}

/** Spec 7.3: the interlock consequence line for the assign dialog. */
export function interlockConsequences(
  accounts: readonly AccountView[],
  key: string,
  next: StrategyKind,
): string[] {
  const others = accounts.filter((a) => a.key !== key && a.enabled && a.strategy !== 'NONE')
  const lines: string[] = []
  if (next === 'NONE') {
    lines.push('This account stops taking entries at the next decision tick; the interlock keeps watching its ledger row.')
    return lines
  }
  if (others.length > 0) {
    const names = others.map((o) => `${o.key} (${o.strategy})`).join(', ')
    lines.push(
      `Both accounts will trade MNQ: entries on ${key} are blocked whenever ${names} holds or is working the opposite side.`,
    )
  } else {
    lines.push('No other account is trading, so the interlock only enforces the operating window.')
  }
  const anyMm = next === 'MM' || others.some((o) => o.strategy === 'MM')
  if (anyMm) lines.push('TSS London-close window (10:45–11:15 ET) stays off because an account runs MM.')
  if (next === 'TSS') lines.push('TSS starts in the engine\u2019s tss.mode (default SHADOW: logs trades, sends no orders).')
  lines.push('Switching strategy resets this account\u2019s phase profit to $0 and starts a fresh state file.')
  return lines
}

// ---- formatting ------------------------------------------------------------------------

const moneyFmt = new Intl.NumberFormat('en-US', {
  style: 'currency',
  currency: 'USD',
  minimumFractionDigits: 0,
  maximumFractionDigits: 0,
})
const moneyCentsFmt = new Intl.NumberFormat('en-US', {
  style: 'currency',
  currency: 'USD',
  minimumFractionDigits: 2,
  maximumFractionDigits: 2,
})

export function money(n: number | null | undefined, opts: { signed?: boolean; cents?: boolean } = {}): string {
  if (n === null || n === undefined || !Number.isFinite(n)) return '—'
  const f = opts.cents ? moneyCentsFmt : moneyFmt
  const abs = f.format(Math.abs(n))
  if (n < 0) return `−${abs}`
  return opts.signed && n > 0 ? `+${abs}` : abs
}

export function price(n: number | null | undefined): string {
  if (n === null || n === undefined || !Number.isFinite(n)) return '—'
  return n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

/** "14:05:09 CT" for a timestamp, in the operator's zone. */
export function clock(iso: string | number | null | undefined, zone = CT): string {
  if (iso === null || iso === undefined) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return '—'
  return `${zonedTime(d, zone).time} ${zone === CT ? 'CT' : zone === ET ? 'ET' : ''}`.trim()
}

export function ago(iso: string | null | undefined, nowMs: number): string {
  if (!iso) return '—'
  const t = Date.parse(iso)
  if (Number.isNaN(t)) return '—'
  const s = Math.max(0, Math.round((nowMs - t) / 1000))
  if (s < 60) return `${s}s ago`
  const m = Math.round(s / 60)
  if (m < 60) return `${m}m ago`
  const h = Math.floor(m / 60)
  return `${h}h ${m % 60}m ago`
}

export function clamp01(x: number): number {
  if (!Number.isFinite(x)) return 0
  return Math.min(1, Math.max(0, x))
}

export function pnlTone(n: number | null | undefined): 'pos' | 'neg' | 'flat' {
  if (n === null || n === undefined || n === 0) return 'flat'
  return n > 0 ? 'pos' : 'neg'
}

export function strategyTone(s: StrategyKind): 'mm' | 'tss' | 'neutral' {
  return s === 'MM' ? 'mm' : s === 'TSS' ? 'tss' : 'neutral'
}

export const STRATEGY_DESCRIPTIONS: Record<StrategyKind, string> = {
  MM: 'Momentum Mix: Model 1 as it runs today, one position at a time, 5 MNQ, 10:00–15:30 ET.',
  TSS: 'Tri-Session Scalp: three 15-minute legs at session opens, fixed $250 target / $1,000 stop.',
  NONE: 'No strategy: the account stays flat; the interlock still tracks it.',
}

import axios from 'axios'
import type { AxiosError } from 'axios'
import type {
  AccountPatch,
  AccountView,
  ChangeLogEntry,
  FleetAccess,
  FleetAccessPatch,
  HedgeEvent,
  HedgeStatus,
  StrategyDay,
} from '../types/fleet'

/**
 * HTTP client for the V8 fleet endpoints (spec section 6). Same axios shape
 * as services/api.ts, plus a typed error so callers can branch on status:
 *   409 -> the engine refused (account not flat, ...) and `reason` says why
 *   403 -> Topstep LIVE is off (live.enabled=false), controls are inert
 *   404 -> endpoint not served by this backend build (optional feeds)
 */
const api = axios.create({
  baseURL: '/api',
  timeout: 10000,
  headers: { 'Content-Type': 'application/json' },
})

export class FleetApiError extends Error {
  readonly status: number
  /** Human-readable cause from the backend (`reason`, `message` or `error`). */
  readonly reason: string
  readonly body: unknown

  constructor(status: number, reason: string, body: unknown) {
    super(reason)
    this.name = 'FleetApiError'
    this.status = status
    this.reason = reason
    this.body = body
  }

  get isConflict(): boolean {
    return this.status === 409
  }

  get isForbidden(): boolean {
    return this.status === 403
  }

  get isNotFound(): boolean {
    return this.status === 404
  }

  get isBadRequest(): boolean {
    return this.status === 400
  }
}

const LIVE_DISABLED = 'Topstep LIVE is off (live.enabled=false); controls are read-only'

function reasonFrom(status: number, body: unknown, fallback: string): string {
  if (body && typeof body === 'object') {
    const b = body as Record<string, unknown>
    for (const key of ['reason', 'message', 'error']) {
      const v = b[key]
      if (typeof v === 'string' && v.trim().length > 0) return v
    }
  }
  if (status === 403) return LIVE_DISABLED
  return fallback
}

/** Normalise any axios failure into a FleetApiError. Never swallows. */
export function toFleetError(err: unknown): FleetApiError {
  if (err instanceof FleetApiError) return err
  if (axios.isAxiosError(err)) {
    const ax = err as AxiosError
    const status = ax.response?.status ?? 0
    const body = ax.response?.data
    const fallback = status === 0 ? 'Engine not reachable' : `HTTP ${status}`
    return new FleetApiError(status, reasonFrom(status, body, fallback), body)
  }
  const msg = err instanceof Error ? err.message : String(err)
  return new FleetApiError(0, msg, undefined)
}

/**
 * The Java controllers wrap list endpoints ({changes: [...]}, {events: [...]}) while the
 * mock server and the spec's TS types use bare arrays. Accept both, never crash on either.
 */
export function asList<T>(data: unknown, key: string): T[] {
  if (Array.isArray(data)) return data as T[]
  if (data && typeof data === 'object') {
    const inner = (data as Record<string, unknown>)[key]
    if (Array.isArray(inner)) return inner as T[]
  }
  return []
}

async function run<T>(call: () => Promise<{ data: T }>): Promise<T> {
  try {
    const res = await call()
    return res.data
  } catch (err) {
    throw toFleetError(err)
  }
}

export const FleetApi = {
  // ---- accounts -----------------------------------------------------------
  getAccounts(): Promise<AccountView[]> {
    return run(() => api.get<unknown>('/accounts')).then((d) => asList<AccountView>(d, 'accounts'))
  },

  getAccount(key: string): Promise<AccountView> {
    return run(() => api.get<AccountView>(`/accounts/${encodeURIComponent(key)}`))
  },

  /** 409 (FleetApiError.isConflict) when strategy/phase change on a non-flat account. */
  patchAccount(key: string, patch: AccountPatch): Promise<AccountView> {
    return run(() => api.patch<AccountView>(`/accounts/${encodeURIComponent(key)}`, patch))
  },

  flatten(key: string): Promise<AccountView> {
    return run(() => api.post<AccountView>(`/accounts/${encodeURIComponent(key)}/flatten`))
  },

  payoutTaken(key: string, amount: number): Promise<AccountView> {
    return run(() =>
      api.post<AccountView>(`/accounts/${encodeURIComponent(key)}/payout-taken`, { amount }),
    )
  },

  // ---- account access (spec 2.5) -----------------------------------------
  getAccess(): Promise<FleetAccess> {
    return run(() => api.get<FleetAccess>('/fleet/access'))
  },

  /** 400 (reason) when confirmAccountName does not match an affected account. */
  patchAccess(patch: FleetAccessPatch): Promise<FleetAccess> {
    return run(() => api.patch<FleetAccess>('/fleet/access', patch))
  },

  stopEngine(): Promise<{ status: string; message: string }> {
    return run(() => api.post<{ status: string; message: string }>('/control/stop'))
  },

  // ---- hedge interlock ----------------------------------------------------
  getHedgeStatus(): Promise<HedgeStatus> {
    return run(() => api.get<HedgeStatus>('/hedge/status'))
  },

  getHedgeEvents(limit = 50): Promise<HedgeEvent[]> {
    return run(() => api.get<unknown>('/hedge/events', { params: { limit } })).then((d) => asList<HedgeEvent>(d, 'events'))
  },

  acknowledgeHedge(): Promise<HedgeStatus> {
    return run(() => api.post<HedgeStatus>('/hedge/acknowledge'))
  },

  // ---- change log ---------------------------------------------------------
  getChanges(limit = 50): Promise<ChangeLogEntry[]> {
    return run(() => api.get<unknown>('/changes', { params: { limit } })).then((d) => asList<ChangeLogEntry>(d, 'changes'))
  },

  // ---- strategy tiles (optional feed, see types/fleet.ts) -----------------
  getStrategiesToday(): Promise<StrategyDay[]> {
    return run(() => api.get<unknown>('/strategies/today')).then((d) => asList<StrategyDay>(d, 'strategies'))
  },

  // ---- engine-wide, existing endpoints -----------------------------------
  killSwitch(reason: string): Promise<{ status: string; message: string }> {
    return run(() =>
      api.post<{ status: string; message: string }>(
        `/control/killswitch?reason=${encodeURIComponent(reason)}`,
      ),
    )
  },
}

export type FleetApiShape = typeof FleetApi

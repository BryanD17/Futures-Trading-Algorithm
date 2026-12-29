import { useCallback, useEffect, useRef, useState } from 'react'
import { FleetApi, toFleetError } from '../../services/fleetApi'
import type { FleetApiError } from '../../services/fleetApi'
import { StatusService } from '../../services/api'
import { tradingWebSocket } from '../../services/websocket'
import type {
  AccountView,
  ChangeLogEntry,
  FleetAccess,
  HedgeEvent,
  HedgeStatus,
  StrategyDay,
} from '../../types/fleet'

export interface EngineState {
  status: string
  mode: string
  liveEnabled: boolean
}

export interface FleetData {
  accounts: AccountView[] | null
  hedge: HedgeStatus | null
  events: HedgeEvent[]
  changes: ChangeLogEntry[]
  access: FleetAccess | null
  strategies: StrategyDay[] | null
  /** true once GET /api/strategies/today answered 404 (backend build without the feed). */
  strategiesUnavailable: boolean
  engine: EngineState | null
  /** Last failure of the primary feed (GET /api/accounts); null when healthy. */
  error: FleetApiError | null
  loading: boolean
  /** ms epoch of the last successful refresh or WS frame. */
  updatedAt: number | null
  refresh: () => Promise<void>
  /** Optimistic replacement after a control call returned the new AccountView. */
  applyAccount: (next: AccountView) => void
  applyHedge: (next: HedgeStatus) => void
  applyAccess: (next: FleetAccess) => void
}

const POLL_MS = 5000

/**
 * One data source for the whole fleet view: REST poll every 5 s (the
 * authoritative snapshot) plus WS `accounts` / `hedge` frames between polls.
 * Secondary feeds (events, changes, access, strategies, engine status) fail
 * independently so a missing endpoint never blanks the account cards.
 */
export function useFleet(): FleetData {
  const [accounts, setAccounts] = useState<AccountView[] | null>(null)
  const [hedge, setHedge] = useState<HedgeStatus | null>(null)
  const [events, setEvents] = useState<HedgeEvent[]>([])
  const [changes, setChanges] = useState<ChangeLogEntry[]>([])
  const [access, setAccess] = useState<FleetAccess | null>(null)
  const [strategies, setStrategies] = useState<StrategyDay[] | null>(null)
  const [strategiesUnavailable, setStrategiesUnavailable] = useState(false)
  const [engine, setEngine] = useState<EngineState | null>(null)
  const [error, setError] = useState<FleetApiError | null>(null)
  const [loading, setLoading] = useState(true)
  const [updatedAt, setUpdatedAt] = useState<number | null>(null)
  const alive = useRef(true)

  const refresh = useCallback(async () => {
    const [acc, hs, ev, ch, ac, st, en] = await Promise.allSettled([
      FleetApi.getAccounts(),
      FleetApi.getHedgeStatus(),
      FleetApi.getHedgeEvents(50),
      FleetApi.getChanges(50),
      FleetApi.getAccess(),
      FleetApi.getStrategiesToday(),
      StatusService.getStatus(),
    ])
    if (!alive.current) return

    if (acc.status === 'fulfilled') {
      setAccounts(acc.value)
      setError(null)
      setUpdatedAt(Date.now())
    } else {
      setError(toFleetError(acc.reason))
    }
    if (hs.status === 'fulfilled') setHedge(hs.value)
    if (ev.status === 'fulfilled') setEvents(ev.value)
    if (ch.status === 'fulfilled') setChanges(ch.value)
    if (ac.status === 'fulfilled') setAccess(ac.value)
    if (st.status === 'fulfilled') {
      setStrategies(st.value)
      setStrategiesUnavailable(false)
    } else if (toFleetError(st.reason).isNotFound) {
      setStrategiesUnavailable(true)
    }
    if (en.status === 'fulfilled') {
      const s = en.value as unknown as Record<string, unknown>
      setEngine({
        status: String(s.status ?? 'STOPPED'),
        mode: String(s.mode ?? 'STOPPED'),
        liveEnabled: Boolean(s.liveEnabled),
      })
    } else {
      setEngine(null)
    }
    setLoading(false)
  }, [])

  useEffect(() => {
    alive.current = true
    void refresh()
    const id = window.setInterval(() => void refresh(), POLL_MS)
    const unsubscribe = tradingWebSocket.subscribeFleet((frame) => {
      if (frame.accounts) {
        setAccounts(frame.accounts)
        setError(null)
        setUpdatedAt(Date.now())
      }
      if (frame.hedge) setHedge(frame.hedge)
    })
    return () => {
      alive.current = false
      window.clearInterval(id)
      unsubscribe()
    }
  }, [refresh])

  const applyAccount = useCallback((next: AccountView) => {
    setAccounts((prev) => (prev ? prev.map((a) => (a.key === next.key ? next : a)) : [next]))
  }, [])

  return {
    accounts,
    hedge,
    events,
    changes,
    access,
    strategies,
    strategiesUnavailable,
    engine,
    error,
    loading,
    updatedAt,
    refresh,
    applyAccount,
    applyHedge: setHedge,
    applyAccess: setAccess,
  }
}

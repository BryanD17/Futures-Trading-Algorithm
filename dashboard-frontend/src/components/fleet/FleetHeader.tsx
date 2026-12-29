import { useMemo, useState } from 'react'
import type { AccountView, FleetAccess, HedgeEvent, HedgeStatus, StrategyDay } from '../../types/fleet'
import { FleetApi, toFleetError } from '../../services/fleetApi'
import type { EngineState } from './useFleet'
import {
  CT,
  ET,
  interlockLabel,
  interlockLight,
  windowsAt,
  windowsFrom,
  zonedTime,
} from './fleetLogic'
import { Chip, Mono, Notice, TwoStepButton } from './ui'
import AccountAccessDialog from './AccountAccessDialog'

export interface FleetHeaderProps {
  accounts: AccountView[]
  hedge: HedgeStatus | null
  events: HedgeEvent[]
  access: FleetAccess | null
  engine: EngineState | null
  strategies: StrategyDay[] | null
  now: number
  phone: boolean
  onAccountsChanged: (next: AccountView) => void
  onAccessChanged: (next: FleetAccess) => void
  onRefresh: () => Promise<void>
}

export default function FleetHeader({
  accounts,
  hedge,
  events,
  access,
  engine,
  strategies,
  now,
  phone,
  onAccountsChanged,
  onAccessChanged,
  onRefresh,
}: FleetHeaderProps) {
  const [accessOpen, setAccessOpen] = useState(false)
  const [message, setMessage] = useState<{ tone: 'ok' | 'danger'; text: string } | null>(null)
  const [busy, setBusy] = useState<'pause' | 'resume' | 'kill' | null>(null)

  const light = interlockLight(hedge, events, now)
  const date = new Date(now)
  const et = zonedTime(date, ET)
  const ct = zonedTime(date, CT)
  const windows = useMemo(() => windowsFrom(strategies), [strategies])
  const windowNow = windowsAt(et.minutes, windows)

  const controlsLocked = engine ? !engine.liveEnabled : false
  const lockedReason = 'Topstep LIVE is off (live.enabled=false): controls return 403'
  const engineLabel = engine ? `${engine.status}${engine.mode && engine.mode !== 'STOPPED' ? ` · ${engine.mode}` : ''}` : 'Engine not reachable'
  const engineTone = !engine ? 'neg' : engine.status === 'RUNNING' ? 'pos' : engine.status === 'PAUSED' ? 'warn' : 'neutral'

  const activeAccounts = accounts.filter((a) => a.enabled)
  const allPaused = activeAccounts.length > 0 && activeAccounts.every((a) => a.paused)

  const setPausedAll = async (paused: boolean) => {
    setBusy(paused ? 'pause' : 'resume')
    setMessage(null)
    const results = await Promise.allSettled(
      activeAccounts.map((a) => FleetApi.patchAccount(a.key, { paused })),
    )
    const failed: string[] = []
    results.forEach((r, i) => {
      if (r.status === 'fulfilled') onAccountsChanged(r.value)
      else failed.push(`${activeAccounts[i].key}: ${toFleetError(r.reason).reason}`)
    })
    setMessage(
      failed.length
        ? { tone: 'danger', text: `${paused ? 'Pause' : 'Resume'} failed for ${failed.join('; ')}` }
        : { tone: 'ok', text: `${paused ? 'Paused' : 'Resumed'} ${activeAccounts.length} account(s); takes effect next tick` },
    )
    setBusy(null)
  }

  const kill = async () => {
    setBusy('kill')
    setMessage(null)
    try {
      const r = await FleetApi.killSwitch('Fleet dashboard kill switch')
      setMessage({ tone: 'ok', text: r.message || 'Kill switch sent' })
      await onRefresh()
    } catch (err) {
      setMessage({ tone: 'danger', text: `Kill switch failed: ${toFleetError(err).reason}` })
    } finally {
      setBusy(null)
    }
  }

  const accessLabel =
    access === null ? 'Account access: unknown' : access.policy === 'SIMULATED' ? 'Practice + eval/funded' : 'Practice only'

  return (
    <header className={`fl-header ${phone ? 'fl-header--phone' : ''}`.trim()} aria-label="Fleet status and controls">
      <div className="fl-header__row">
        <div className="fl-header__brand">
          <h2 className="fl-header__title">Fleet</h2>
          <Chip tone={engineTone} title="GET /api/status">
            <span className={`fl-dot fl-dot--${engineTone}`} aria-hidden="true" />
            {engineLabel}
          </Chip>
          {controlsLocked && <Chip tone="warn">controls read-only</Chip>}
        </div>

        <div className="fl-header__clocks" aria-label="Clocks">
          <div className="fl-clock">
            <span className="fl-clock__zone">ET</span>
            <Mono className="fl-clock__time">{et.time}</Mono>
          </div>
          <div className="fl-clock">
            <span className="fl-clock__zone">CT</span>
            <Mono className="fl-clock__time">{ct.time}</Mono>
          </div>
          <div className="fl-window" aria-live="polite">
            {windowNow.live.length > 0 ? (
              windowNow.live.map((w) => (
                <Chip key={`${w.strategy}-${w.label}`} tone={w.strategy === 'MM' ? 'mm' : 'tss'}>
                  LIVE NOW · {w.strategy} {w.label} until {w.endEt} ET
                </Chip>
              ))
            ) : (
              <Chip tone="neutral">
                No window live
                {windowNow.next
                  ? ` · next ${windowNow.next.window.strategy} ${windowNow.next.window.label} at ${windowNow.next.window.startEt} ET`
                  : ''}
              </Chip>
            )}
          </div>
        </div>
      </div>

      <div className="fl-header__row fl-header__row--controls">
        <div className={`fl-light fl-light--${light}`} role="status" aria-label={`Hedge interlock: ${interlockLabel(light, hedge)}`}>
          <span className="fl-light__lamp" aria-hidden="true" />
          <div className="fl-light__text">
            <span className="fl-light__name">Hedge interlock</span>
            <span className="fl-light__state">{interlockLabel(light, hedge)}</span>
            <span className="fl-light__age">
              {hedge ? (
                <>
                  {hedge.ledgerAgeSeconds == null ? 'never reconciled' : <>reconciled <Mono>{Math.round(hedge.ledgerAgeSeconds)}s</Mono> ago</>}
                </>
              ) : (
                'no ledger status'
              )}
            </span>
          </div>
        </div>

        <div className="fl-header__actions">
          <button
            type="button"
            className={`fl-btn ${access?.policy === 'SIMULATED' ? 'fl-btn--warn' : 'fl-btn--default'}`}
            onClick={() => setAccessOpen(true)}
            aria-haspopup="dialog"
            title="GET/PATCH /api/fleet/access"
          >
            {accessLabel}
            {access?.effectiveAtRestart && <span className="fl-badge-dot" title="takes effect at next engine start" />}
          </button>
          <TwoStepButton
            label={allPaused ? 'Resume all' : 'Pause all'}
            confirmLabel={allPaused ? 'Confirm: resume all accounts' : 'Confirm: pause all accounts'}
            variant={allPaused ? 'primary' : 'warn'}
            onConfirm={() => setPausedAll(!allPaused)}
            disabled={controlsLocked || activeAccounts.length === 0}
            disabledReason={controlsLocked ? lockedReason : 'No enabled accounts'}
            busy={busy === 'pause' || busy === 'resume'}
          />
          <TwoStepButton
            label="Kill switch"
            confirmLabel="Confirm: flatten everything and stop"
            variant="danger"
            onConfirm={kill}
            disabled={controlsLocked}
            disabledReason={lockedReason}
            busy={busy === 'kill'}
          />
        </div>
      </div>

      {message && (
        <Notice tone={message.tone} role="status">
          {message.text}
        </Notice>
      )}

      <AccountAccessDialog
        open={accessOpen}
        onClose={() => setAccessOpen(false)}
        access={access}
        accounts={accounts}
        engine={engine}
        onChanged={onAccessChanged}
        onEngineStopped={() => void onRefresh()}
      />
    </header>
  )
}

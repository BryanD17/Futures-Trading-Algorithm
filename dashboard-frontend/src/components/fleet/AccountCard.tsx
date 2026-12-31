import { useState } from 'react'
import type { AccountView } from '../../types/fleet'
import { FleetApi, toFleetError } from '../../services/fleetApi'
import { PHASE_TARGET, ago, clock, isFlat, money, phaseProgress, pnlTone, price, strategyTone } from './fleetLogic'
import { Chip, KeyValue, Meter, Mono, Notice, Panel, TwoStepButton } from './ui'

export interface AccountCardProps {
  account: AccountView
  now: number
  /** true when live.enabled=false: every control answers 403. */
  controlsLocked: boolean
  pausedForHedge: boolean
  onAssign: (account: AccountView) => void
  onChanged: (next: AccountView) => void
}

const STATUS_TONE: Record<AccountView['status'], 'pos' | 'neg' | 'warn' | 'neutral' | 'info'> = {
  TRADING: 'pos',
  FLAT: 'neutral',
  DAY_ENDED_WIN: 'pos',
  DAY_ENDED_LOSS: 'neg',
  PHASE_DONE: 'info',
  BLOWN: 'neg',
  PAUSED: 'warn',
  DISABLED: 'neutral',
}

const STATUS_TEXT: Record<AccountView['status'], string> = {
  TRADING: 'Trading',
  FLAT: 'Flat',
  DAY_ENDED_WIN: 'Day ended: win cap',
  DAY_ENDED_LOSS: 'Day ended: loss cap',
  PHASE_DONE: 'Phase done',
  BLOWN: 'Blown',
  PAUSED: 'Paused',
  DISABLED: 'Disabled',
}

export default function AccountCard({ account: a, now, controlsLocked, pausedForHedge, onAssign, onChanged }: AccountCardProps) {
  const [busy, setBusy] = useState<'pause' | 'flatten' | 'kill' | null>(null)
  const [message, setMessage] = useState<{ tone: 'ok' | 'danger'; text: string } | null>(null)

  const lockedReason = 'Topstep LIVE is off (live.enabled=false): controls return 403'
  const flat = isFlat(a)
  const progress = phaseProgress(a)
  const total = a.todayPnl + a.openPnl

  const act = async (kind: 'pause' | 'flatten' | 'kill', fn: () => Promise<AccountView>, okText: string) => {
    setBusy(kind)
    setMessage(null)
    try {
      const next = await fn()
      onChanged(next)
      setMessage({ tone: 'ok', text: okText })
    } catch (err) {
      setMessage({ tone: 'danger', text: toFleetError(err).reason })
    } finally {
      setBusy(null)
    }
  }

  const togglePause = () =>
    act(
      'pause',
      () => FleetApi.patchAccount(a.key, { paused: !a.paused }),
      a.paused ? 'Resumed; takes effect next tick' : 'Paused; no new entries from next tick',
    )

  const flatten = () => act('flatten', () => FleetApi.flatten(a.key), 'Flatten sent: position closed, orders cancelled')

  const kill = () =>
    act(
      'kill',
      async () => {
        await FleetApi.flatten(a.key)
        return FleetApi.patchAccount(a.key, { enabled: false, paused: true })
      },
      'Killed: flattened and disabled. Re-enable from Assign.',
    )

  return (
    <Panel
      as="article"
      className={`fl-account fl-account--${a.strategy.toLowerCase()} ${a.enabled ? '' : 'is-disabled'}`.trim()}
      title={
        <span className="fl-account__title">
          <span className="fl-account__key" aria-label={`Account ${a.key}`}>{a.key}</span>
          <span>{a.displayName}</span>
          <Mono className="fl-muted fl-account__id">{a.id}</Mono>
        </span>
      }
      subtitle={
        <span className="fl-chips">
          <Chip tone={strategyTone(a.strategy)} title="Strategy">{a.strategy}</Chip>
          <Chip tone={a.mode === 'LIVE' ? 'neg' : 'info'} title="LIVE sends orders; SHADOW logs them">{a.mode}</Chip>
          <Chip title="Phase">{a.phase}</Chip>
          <Chip title="Payout path">{a.path}</Chip>
          <Chip tone={a.accountClass === 'PRACTICE' ? 'neutral' : 'warn'} title="Account class (spec 2.5)">{a.accountClass}</Chip>
          <Chip tone={STATUS_TONE[a.status]} title="Status">
            {STATUS_TEXT[a.status]}
            {pausedForHedge && a.status === 'PAUSED' ? ' (hedge)' : ''}
          </Chip>
        </span>
      }
      actions={
        <button type="button" className="fl-btn fl-btn--default fl-btn--sm" onClick={() => onAssign(a)} aria-haspopup="dialog">
          Assign…
        </button>
      }
      footer={
        <span className="fl-asof">
          {a.syncedAt ? `After fees · matched with TopstepX ${ago(a.syncedAt, now)}` : 'Gross of commissions'} · as of {clock(now)}
          {a.lastDecision && <> · last decision {ago(a.lastDecision.at, now)}</>}
        </span>
      }
    >
      <div className="fl-account__balance">
        <div>
          <div className="fl-label">Balance</div>
          <Mono className="fl-num fl-num--xl">{money(a.balance)}</Mono>
        </div>
        <div className="fl-account__phase">
          <div className="fl-label">
            Phase profit <span className="fl-muted">→ {money(PHASE_TARGET)}</span>
          </div>
          <Mono className={`fl-num fl-num--lg fl-tone-${pnlTone(a.phaseProfit)}`}>{money(a.phaseProfit, { signed: true })}</Mono>
          <Meter value={progress} tone={a.strategy === 'TSS' ? 'tss' : 'mm'} label={`Phase progress ${Math.round(progress * 100)}%`} />
          <div className="fl-meter__caption">
            <span>{Math.round(progress * 100)}%</span>
            <span>{money(Math.max(0, PHASE_TARGET - a.phaseProfit))} to go</span>
          </div>
        </div>
      </div>

      <dl className="fl-kv-grid fl-kv-grid--3">
        <KeyValue label="MLL floor" hint="Trails the highest end-of-day balance; $0 once locked or after a payout">
          <Mono>{money(a.mllFloor)}</Mono>
        </KeyValue>
        <KeyValue label="Room to MLL">
          <Mono className={`fl-tone-${a.roomToMll < 500 ? 'neg' : a.roomToMll < 1000 ? 'warn' : 'flat'}`}>{money(a.roomToMll)}</Mono>
        </KeyValue>
        <KeyValue label="Today P&L" hint={a.syncedAt ? 'Realised + open; your own trades count too' : 'Realised + open, gross'}>
          <Mono className={`fl-tone-${pnlTone(total)}`}>{money(total, { signed: true, cents: true })}</Mono>
          <span className="fl-muted fl-small"> ({money(a.todayPnl, { signed: true })} booked, {money(a.openPnl, { signed: true })} open)</span>
          {typeof a.handToday === 'number' && (a.handTradesToday ?? 0) > 0 && (
            <div className="fl-muted fl-small">
              {money(a.handToday, { signed: true, cents: true })} by hand, {a.handTradesToday} {a.handTradesToday === 1 ? 'trade' : 'trades'}
            </div>
          )}
        </KeyValue>
        <KeyValue label="Room to loss limit">
          <Mono className={`fl-tone-${a.dayLossRoom !== null && a.dayLossRoom < 300 ? 'neg' : 'flat'}`}>
            {a.dayLossRoom === null ? 'off' : money(a.dayLossRoom)}
          </Mono>
        </KeyValue>
        <KeyValue label="Room to win limit">
          <Mono>{a.dayWinRoom === null ? 'off' : money(a.dayWinRoom)}</Mono>
        </KeyValue>
        <KeyValue label="Working orders">
          <Mono>{a.workingOrders}</Mono>
        </KeyValue>
      </dl>

      <div className={`fl-position ${a.position ? `fl-position--${a.position.side.toLowerCase()}` : 'fl-position--flat'}`} aria-label="Open position">
        {a.position ? (
          <>
            <Chip tone={a.position.side === 'LONG' ? 'pos' : 'neg'}>{a.position.side}</Chip>
            <Mono>
              {a.position.qty} {a.position.symbol}
            </Mono>
            <span className="fl-muted">@</span>
            <Mono>{price(a.position.avgPrice)}</Mono>
            <Mono className={`fl-tone-${pnlTone(a.openPnl)}`}>{money(a.openPnl, { signed: true, cents: true })}</Mono>
            <span className="fl-muted fl-small">since {clock(a.position.since)} ({ago(a.position.since, now)})</span>
          </>
        ) : (
          <span className="fl-muted">Flat{a.workingOrders > 0 ? `, ${a.workingOrders} working order(s)` : ''}</span>
        )}
      </div>

      <p className="fl-decision" title={a.lastDecision ? clock(a.lastDecision.at) : undefined}>
        <span className="fl-label">Last decision</span>
        {a.lastDecision ? (
          <>
            <Mono className="fl-muted fl-small">{clock(a.lastDecision.at)}</Mono> {a.lastDecision.text}
          </>
        ) : (
          <span className="fl-muted">none yet</span>
        )}
      </p>

      <div className="fl-account__controls" role="group" aria-label={`Controls for account ${a.key}`}>
        <TwoStepButton
          label={a.paused ? 'Resume' : 'Pause'}
          confirmLabel={a.paused ? `Confirm: resume ${a.key}` : `Confirm: pause ${a.key}`}
          variant={a.paused ? 'primary' : 'default'}
          onConfirm={togglePause}
          disabled={controlsLocked || !a.enabled}
          disabledReason={controlsLocked ? lockedReason : 'Account is disabled; re-enable from Assign'}
          busy={busy === 'pause'}
          size="sm"
        />
        <TwoStepButton
          label="Flatten"
          confirmLabel={`Confirm: flatten ${a.key} at market`}
          variant="warn"
          onConfirm={flatten}
          disabled={controlsLocked || flat}
          disabledReason={controlsLocked ? lockedReason : 'Already flat with no working orders'}
          busy={busy === 'flatten'}
          size="sm"
        />
        <TwoStepButton
          label="Kill"
          confirmLabel={`Confirm: flatten and disable ${a.key}`}
          variant="danger"
          onConfirm={kill}
          disabled={controlsLocked || !a.enabled}
          disabledReason={controlsLocked ? lockedReason : 'Already disabled'}
          busy={busy === 'kill'}
          size="sm"
        />
      </div>
      {message && (
        <Notice tone={message.tone} role="status">
          {message.text}
        </Notice>
      )}
    </Panel>
  )
}

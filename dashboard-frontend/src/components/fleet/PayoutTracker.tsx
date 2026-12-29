import { useId, useState } from 'react'
import type { AccountView } from '../../types/fleet'
import { FleetApi, toFleetError } from '../../services/fleetApi'
import { clock, money, pathLabel, payoutChecklist, strategyTone } from './fleetLogic'
import { Chip, Meter, Mono, Notice, Panel, TwoStepButton } from './ui'

export interface PayoutTrackerProps {
  account: AccountView
  now: number
  controlsLocked: boolean
  onChanged: (next: AccountView) => void
}

/**
 * Spec 5 / 7.5. Informational only: the engine's own limits are elsewhere.
 * "Mark payout taken" is the one write: it resets the tracker and the MLL
 * floor to $0 because the engine cannot see payouts.
 */
export default function PayoutTracker({ account: a, now, controlsLocked, onChanged }: PayoutTrackerProps) {
  const [open, setOpen] = useState(false)
  const [amount, setAmount] = useState('')
  const [busy, setBusy] = useState(false)
  const [message, setMessage] = useState<{ tone: 'ok' | 'danger'; text: string } | null>(null)
  const inputId = useId()

  const items = payoutChecklist(a)
  const allDone = items.every((i) => i.done)
  const parsed = Number(amount)
  // Positive is the only hard rule: the engine's max request is advisory and
  // may lag what Topstep actually paid, so above-max only warns.
  const amountOk = Number.isFinite(parsed) && parsed > 0
  const amountOverMax = amountOk && parsed > a.payout.maxRequest

  const submit = async () => {
    setBusy(true)
    setMessage(null)
    try {
      const next = await FleetApi.payoutTaken(a.key, parsed)
      onChanged(next)
      setMessage({ tone: 'ok', text: `Payout of ${money(parsed)} recorded. Tracker reset, MLL floor $0.` })
      setOpen(false)
      setAmount('')
    } catch (err) {
      setMessage({ tone: 'danger', text: toFleetError(err).reason })
    } finally {
      setBusy(false)
    }
  }

  return (
    <Panel
      className="fl-payout"
      title={
        <span className="fl-row">
          Payout · <span className="fl-account__key">{a.key}</span>
          <Chip tone={strategyTone(a.strategy)}>{a.strategy}</Chip>
          <Chip>{pathLabel(a.path)} path</Chip>
          <Chip tone={a.payout.eligible ? 'pos' : 'neutral'}>{a.payout.eligible ? 'Eligible' : 'Not eligible'}</Chip>
        </span>
      }
      subtitle={a.path === 'STANDARD' ? '5 winning days of $150+ since the last payout' : '3 traded days and best day ≤ 40% of net profit'}
      footer={
        <span className="fl-asof">
          Gross of commissions; Topstep day rolls 17:00 CT, locks 16:00 CT for payouts · as of {clock(now)}
        </span>
      }
    >
      <ul className="fl-checklist" aria-label={`${pathLabel(a.path)} path checklist`}>
        {items.map((it) => (
          <li key={it.label} className={`fl-checklist__item ${it.done ? 'is-done' : ''}`.trim()}>
            <span className="fl-checklist__mark" aria-hidden="true">{it.done ? '✓' : '○'}</span>
            <span className="fl-checklist__label">
              {it.label}
              <span className="fl-sr-only">{it.done ? ' (met)' : ' (not met)'}</span>
            </span>
            <Mono className="fl-checklist__value">{it.value}</Mono>
            <Meter value={it.fraction} tone={it.done ? 'pos' : 'warn'} label={`${it.label}: ${it.value}`} />
          </li>
        ))}
      </ul>

      <dl className="fl-kv-grid fl-kv-grid--3">
        <div className="fl-kv">
          <dt className="fl-kv__label">Best day</dt>
          <dd className="fl-kv__value"><Mono>{money(a.payout.bestDay)}</Mono></dd>
        </div>
        <div className="fl-kv">
          <dt className="fl-kv__label">Net since reset</dt>
          <dd className="fl-kv__value"><Mono>{money(a.payout.netSinceReset, { signed: true })}</Mono></dd>
        </div>
        <div className="fl-kv">
          <dt className="fl-kv__label">Max request</dt>
          <dd className="fl-kv__value">
            <Mono className="fl-num--lg">{money(a.payout.maxRequest)}</Mono>
            <span className="fl-muted fl-small"> min(50% balance, cap)</span>
          </dd>
        </div>
        <div className="fl-kv">
          <dt className="fl-kv__label">MLL floor</dt>
          <dd className="fl-kv__value"><Mono>{money(a.mllFloor)}</Mono></dd>
        </div>
        <div className="fl-kv">
          <dt className="fl-kv__label">Winning days</dt>
          <dd className="fl-kv__value"><Mono>{a.payout.winningDays}</Mono></dd>
        </div>
        <div className="fl-kv">
          <dt className="fl-kv__label">Traded days</dt>
          <dd className="fl-kv__value"><Mono>{a.payout.tradedDays}</Mono></dd>
        </div>
      </dl>

      {!allDone && !a.payout.eligible && <p className="fl-muted fl-small">Checklist incomplete; the engine reports not eligible.</p>}

      <div className="fl-payout__actions">
        {!open ? (
          <button
            type="button"
            className="fl-btn fl-btn--default fl-btn--sm"
            onClick={() => setOpen(true)}
            disabled={controlsLocked}
            title={controlsLocked ? 'Topstep LIVE is off (live.enabled=false): returns 403' : 'POST /api/accounts/{key}/payout-taken'}
          >
            Mark payout taken…
          </button>
        ) : (
          <div className="fl-payout__form">
            <label className="fl-field__label" htmlFor={inputId}>Amount withdrawn (USD)</label>
            <div className="fl-row">
              <input
                id={inputId}
                className="fl-input fl-input--amount"
                inputMode="decimal"
                type="number"
                min={0}
                step={1}
                value={amount}
                onChange={(e) => setAmount(e.target.value)}
                aria-invalid={amount.length > 0 && !amountOk}
                aria-describedby={`${inputId}-hint`}
                autoFocus
              />
              <TwoStepButton
                label="Mark taken"
                confirmLabel={`Confirm: reset tracker, MLL to $0 (${amountOk ? money(parsed) : '—'})`}
                variant="warn"
                onConfirm={submit}
                disabled={!amountOk}
                disabledReason="Enter a positive amount"
                busy={busy}
                size="sm"
              />
              <button type="button" className="fl-btn fl-btn--ghost fl-btn--sm" onClick={() => { setOpen(false); setAmount('') }}>
                Cancel
              </button>
            </div>
            <p id={`${inputId}-hint`} className="fl-field__hint">
              {amountOverMax && <strong>Above the tracker&rsquo;s max request of {money(a.payout.maxRequest)}. </strong>}
              Resets winning/traded days and sets the MLL floor to $0. The engine cannot see payouts; this is your record.
            </p>
          </div>
        )}
      </div>
      {message && <Notice tone={message.tone} role="status">{message.text}</Notice>}
    </Panel>
  )
}

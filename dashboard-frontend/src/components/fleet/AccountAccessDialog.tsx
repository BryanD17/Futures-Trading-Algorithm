import { useEffect, useId, useMemo, useState } from 'react'
import type { AccountView, FleetAccess } from '../../types/fleet'
import { FleetApi, toFleetError } from '../../services/fleetApi'
import type { EngineState } from './useFleet'
import { Chip, Dialog, Field, Notice, TwoStepButton } from './ui'

/**
 * Spec 2.5: the Account access switch.
 *  - Practice only  -> Practice + eval/funded (SIMULATED): three steps.
 *      1. show which configured accounts become tradeable
 *      2. type one of their names (the backend re-checks; 400 on mismatch)
 *      3. confirm; then "takes effect at next engine start" + Stop-engine offer
 *  - back to Practice only: one step, immediate for new entries.
 */
export interface AccountAccessDialogProps {
  open: boolean
  onClose: () => void
  access: FleetAccess | null
  accounts: AccountView[]
  engine: EngineState | null
  onChanged: (next: FleetAccess) => void
  onEngineStopped?: () => void
}

type Step = 1 | 2 | 3 | 'done'

export default function AccountAccessDialog({
  open,
  onClose,
  access,
  accounts,
  engine,
  onChanged,
  onEngineStopped,
}: AccountAccessDialogProps) {
  // Direction is fixed when the dialog opens; the live `access` prop flips as
  // soon as the PATCH succeeds and must not swap the dialog's branch mid-flow.
  const [widening, setWidening] = useState(true)
  const [step, setStep] = useState<Step>(1)
  const [typed, setTyped] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [result, setResult] = useState<FleetAccess | null>(null)
  const [stopped, setStopped] = useState(false)
  const inputId = useId()

  useEffect(() => {
    if (open) {
      setWidening(access?.policy !== 'SIMULATED')
      setStep(1)
      setTyped('')
      setBusy(false)
      setError(null)
      setResult(null)
      setStopped(false)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open])

  const affected = useMemo(() => {
    const keys = access?.accountsAffected ?? []
    const list = accounts.filter((a) => keys.includes(a.key))
    return list.length ? list : accounts.filter((a) => a.accountClass !== 'PRACTICE')
  }, [access, accounts])

  const candidates = useMemo(
    () => (affected.length ? affected : accounts).flatMap((a) => [a.displayName, a.id]),
    [affected, accounts],
  )
  const typedMatches = candidates.some((c) => c.toLowerCase() === typed.trim().toLowerCase())

  const submit = async (policy: 'PRACTICE' | 'SIMULATED') => {
    setBusy(true)
    setError(null)
    try {
      const next = await FleetApi.patchAccess(
        policy === 'SIMULATED' ? { policy, confirmAccountName: typed.trim() } : { policy },
      )
      onChanged(next)
      setResult(next)
      setStep('done')
    } catch (err) {
      const e = toFleetError(err)
      setError(e.reason)
      if (e.isBadRequest) setStep(2)
    } finally {
      setBusy(false)
    }
  }

  const stopEngine = async () => {
    setBusy(true)
    setError(null)
    try {
      await FleetApi.stopEngine()
      setStopped(true)
      onEngineStopped?.()
    } catch (err) {
      setError(toFleetError(err).reason)
    } finally {
      setBusy(false)
    }
  }

  const engineRunning = engine ? engine.status !== 'STOPPED' : true

  // ---- narrowing back to Practice only: one step --------------------------------
  if (!widening) {
    return (
      <Dialog
        open={open}
        onClose={onClose}
        title="Account access"
        description="Currently: Practice + eval/funded (topstep.allowedAccounts=SIMULATED)."
        footer={
          <>
            <button type="button" className="fl-btn fl-btn--ghost" onClick={onClose}>
              Close
            </button>
            {step !== 'done' && (
              <button
                type="button"
                className="fl-btn fl-btn--primary"
                onClick={() => void submit('PRACTICE')}
                disabled={busy}
                data-autofocus
              >
                {busy ? 'Working…' : 'Back to Practice only'}
              </button>
            )}
          </>
        }
      >
        {step === 'done' ? (
          <Notice tone="ok">Policy is Practice only. Combine and XFA accounts get no new entries from now on.</Notice>
        ) : (
          <>
            <p>
              Switching back takes effect immediately for new entries. Open positions on Combine or XFA accounts are
              not touched; flatten them from their cards if needed.
            </p>
            {access?.effectiveAtRestart && (
              <Notice tone="warn">
                The current SIMULATED policy was written while the engine was running and has not been applied yet.
              </Notice>
            )}
            {error && <Notice tone="danger">{error}</Notice>}
          </>
        )}
      </Dialog>
    )
  }

  // ---- widening: three steps ---------------------------------------------------------
  const stepLabel = step === 'done' ? 'Done' : `Step ${step} of 3`
  return (
    <Dialog
      open={open}
      onClose={onClose}
      tone="warn"
      title="Allow eval / funded accounts"
      description={`${stepLabel}. Writes topstep.allowedAccounts=SIMULATED to ~/topstep-trading/accounts.json; the engine never widens this by itself.`}
      footer={
        <>
          <button type="button" className="fl-btn fl-btn--ghost" onClick={onClose}>
            {step === 'done' ? 'Close' : 'Cancel'}
          </button>
          {step === 1 && (
            <button type="button" className="fl-btn fl-btn--primary" onClick={() => setStep(2)} data-autofocus>
              Next: type account name
            </button>
          )}
          {step === 2 && (
            <>
              <button type="button" className="fl-btn fl-btn--ghost" onClick={() => setStep(1)}>
                Back
              </button>
              <button
                type="button"
                className="fl-btn fl-btn--primary"
                onClick={() => setStep(3)}
                disabled={!typedMatches}
                aria-disabled={!typedMatches}
                title={typedMatches ? undefined : 'Type the exact account name or id'}
              >
                Next: review
              </button>
            </>
          )}
          {step === 3 && (
            <>
              <button type="button" className="fl-btn fl-btn--ghost" onClick={() => setStep(2)}>
                Back
              </button>
              <button
                type="button"
                className="fl-btn fl-btn--warn"
                onClick={() => void submit('SIMULATED')}
                disabled={busy}
                data-autofocus
              >
                {busy ? 'Working…' : 'Confirm: allow eval / funded'}
              </button>
            </>
          )}
        </>
      }
    >
      {step === 1 && (
        <>
          <p className="fl-dialog__lead">These configured accounts become tradeable once the engine restarts:</p>
          {affected.length === 0 ? (
            <Notice tone="info">
              No configured account has class Combine or XFA yet. You can still widen the policy now and set an
              account&rsquo;s class in its Assign dialog afterwards.
            </Notice>
          ) : (
            <ul className="fl-list">
              {affected.map((a) => (
                <li key={a.key} className="fl-list__row">
                  <span>
                    <strong>{a.displayName}</strong> <span className="fl-muted">({a.id})</span>
                  </span>
                  <span className="fl-chips">
                    <Chip tone="warn">{a.accountClass}</Chip>
                    <Chip tone={a.strategy === 'MM' ? 'mm' : a.strategy === 'TSS' ? 'tss' : 'neutral'}>{a.strategy}</Chip>
                    <Chip>{a.phase}</Chip>
                  </span>
                </li>
              ))}
            </ul>
          )}
          <p className="fl-muted">
            Topstep allows API trading on Combine and Express Funded (simulated) accounts, never on a Live Funded
            account; the guard keeps refusing anything with <code>simulated=false</code>.
          </p>
        </>
      )}

      {step === 2 && (
        <>
          <Field
            label="Type the account name or id to continue"
            htmlFor={inputId}
            hint={
              <>
                Accepted: {candidates.map((c, i) => (
                  <span key={c}>
                    {i > 0 && ', '}
                    <code>{c}</code>
                  </span>
                ))}
              </>
            }
          >
            <input
              id={inputId}
              className="fl-input"
              value={typed}
              onChange={(e) => setTyped(e.target.value)}
              autoComplete="off"
              spellCheck={false}
              data-autofocus
              aria-invalid={typed.length > 0 && !typedMatches}
            />
          </Field>
          {error && <Notice tone="danger">{error}</Notice>}
        </>
      )}

      {step === 3 && (
        <>
          <Notice tone="warn">
            Confirming authorises the engine to trade real evaluation or funded accounts under this login. This is
            the one place your click is that authorisation.
          </Notice>
          <dl className="fl-kv-grid">
            <div className="fl-kv">
              <dt className="fl-kv__label">Policy</dt>
              <dd className="fl-kv__value">PRACTICE → SIMULATED</dd>
            </div>
            <div className="fl-kv">
              <dt className="fl-kv__label">Confirmed with</dt>
              <dd className="fl-kv__value">{typed.trim()}</dd>
            </div>
            <div className="fl-kv">
              <dt className="fl-kv__label">Takes effect</dt>
              <dd className="fl-kv__value">{engineRunning ? 'At the next engine start' : 'At the next engine start (engine is stopped)'}</dd>
            </div>
          </dl>
          {error && <Notice tone="danger">{error}</Notice>}
        </>
      )}

      {step === 'done' && result && (
        <>
          <Notice tone="ok">Policy written: {result.policy}. Logged to the change log.</Notice>
          {result.effectiveAtRestart ? (
            <>
              <Notice tone="warn">
                Takes effect at the next engine start. The running engine keeps enforcing Practice only until then.
              </Notice>
              {stopped ? (
                <Notice tone="info">Engine stop requested. Start it again from the Overview tab when ready.</Notice>
              ) : (
                <div className="fl-row">
                  <TwoStepButton
                    label="Stop engine now"
                    confirmLabel="Confirm: stop engine"
                    variant="danger"
                    onConfirm={stopEngine}
                    busy={busy}
                  />
                  <span className="fl-muted">Stop flattens nothing by itself; flatten accounts first if needed.</span>
                </div>
              )}
            </>
          ) : (
            <Notice tone="info">The engine is stopped; the policy applies when it starts.</Notice>
          )}
          {error && <Notice tone="danger">{error}</Notice>}
        </>
      )}
    </Dialog>
  )
}

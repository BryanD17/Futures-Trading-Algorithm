import { useEffect, useId, useMemo, useState } from 'react'
import type {
  AccountClass,
  AccountPatch,
  AccountPhase,
  AccountView,
  FleetAccess,
  PayoutPath,
  StrategyKind,
} from '../../types/fleet'
import { FleetApi, toFleetError } from '../../services/fleetApi'
import { STRATEGY_DESCRIPTIONS, interlockConsequences, isFlat, notFlatReason, strategyTone } from './fleetLogic'
import { Chip, Dialog, Field, Notice, TwoStepButton } from './ui'

export interface AssignStrategyDialogProps {
  open: boolean
  account: AccountView | null
  accounts: AccountView[]
  access: FleetAccess | null
  controlsLocked: boolean
  onClose: () => void
  onChanged: (next: AccountView) => void
}

type Stage = 'edit' | 'review' | 'done'

interface Draft {
  strategy: StrategyKind
  phase: AccountPhase
  path: PayoutPath
  accountClass: AccountClass
  enabled: boolean
}

const STRATEGIES: StrategyKind[] = ['MM', 'TSS', 'NONE']
const FIELD_LABEL: Record<keyof Draft, string> = {
  strategy: 'Strategy',
  phase: 'Phase',
  path: 'Payout path',
  accountClass: 'Account class',
  enabled: 'Enabled',
}

function draftFrom(a: AccountView): Draft {
  return { strategy: a.strategy, phase: a.phase, path: a.path, accountClass: a.accountClass, enabled: a.enabled }
}

function diff(a: AccountView, d: Draft): AccountPatch {
  const out: AccountPatch = {}
  if (d.strategy !== a.strategy) out.strategy = d.strategy
  if (d.phase !== a.phase) out.phase = d.phase
  if (d.path !== a.path) out.path = d.path
  if (d.accountClass !== a.accountClass) out.accountClass = d.accountClass
  if (d.enabled !== a.enabled) out.enabled = d.enabled
  return out
}

/**
 * Spec 7.3. Review -> Confirm is the two-step; a 409 from the engine (not flat)
 * surfaces its reason with a "Flatten, then switch" offer that is itself armed
 * in two steps because it closes a position at market.
 */
export default function AssignStrategyDialog({
  open,
  account,
  accounts,
  access,
  controlsLocked,
  onClose,
  onChanged,
}: AssignStrategyDialogProps) {
  const [draft, setDraft] = useState<Draft | null>(null)
  const [stage, setStage] = useState<Stage>('edit')
  const [busy, setBusy] = useState(false)
  const [conflict, setConflict] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const id = useId()

  // Reset only when the dialog opens or targets another account. The account
  // object itself is replaced by every WS frame; keying on it would wipe the
  // operator's edits once a second.
  const accountKey = account?.key ?? null
  useEffect(() => {
    if (!open || !accountKey) return
    setDraft(account ? draftFrom(account) : null)
    setStage('edit')
    setBusy(false)
    setConflict(null)
    setError(null)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, accountKey])

  const patch = useMemo(() => (account && draft ? diff(account, draft) : {}), [account, draft])
  const changed = Object.keys(patch).length > 0
  const needsFlat = patch.strategy !== undefined || patch.phase !== undefined
  const consequences = useMemo(
    () => (account && draft ? interlockConsequences(accounts, account.key, draft.strategy) : []),
    [accounts, account, draft],
  )

  if (!account || !draft) return null
  const a = account
  const flat = isFlat(a)
  const classNeedsSimulated = draft.accountClass !== 'PRACTICE'
  const policyOk = access?.policy === 'SIMULATED'

  const submit = async () => {
    setBusy(true)
    setError(null)
    setConflict(null)
    try {
      const next = await FleetApi.patchAccount(a.key, patch)
      onChanged(next)
      setStage('done')
    } catch (err) {
      const e = toFleetError(err)
      if (e.isConflict) setConflict(e.reason)
      else setError(e.reason)
    } finally {
      setBusy(false)
    }
  }

  const flattenThenSwitch = async () => {
    setBusy(true)
    setError(null)
    try {
      const flattened = await FleetApi.flatten(a.key)
      onChanged(flattened)
      const next = await FleetApi.patchAccount(a.key, patch)
      onChanged(next)
      setConflict(null)
      setStage('done')
    } catch (err) {
      const e = toFleetError(err)
      if (e.isConflict) setConflict(`Still refused after flatten: ${e.reason}`)
      else setError(e.reason)
    } finally {
      setBusy(false)
    }
  }

  const update = <K extends keyof Draft>(k: K, v: Draft[K]) => setDraft((d) => (d ? { ...d, [k]: v } : d))

  return (
    <Dialog
      open={open}
      onClose={onClose}
      size="lg"
      title={
        <>
          Assign strategy · <span className="fl-account__key">{a.key}</span> {a.displayName}
        </>
      }
      description={stage === 'review' ? 'Step 2 of 2: review and confirm.' : stage === 'done' ? 'Applied.' : 'Step 1 of 2: choose, then review.'}
      footer={
        <>
          <button type="button" className="fl-btn fl-btn--ghost" onClick={onClose}>
            {stage === 'done' ? 'Close' : 'Cancel'}
          </button>
          {stage === 'edit' && (
            <button
              type="button"
              className="fl-btn fl-btn--primary"
              onClick={() => setStage('review')}
              disabled={!changed || controlsLocked}
              aria-disabled={!changed || controlsLocked}
              title={controlsLocked ? 'Topstep LIVE is off: PATCH returns 403' : !changed ? 'Nothing changed' : undefined}
            >
              Review changes
            </button>
          )}
          {stage === 'review' && (
            <>
              <button type="button" className="fl-btn fl-btn--ghost" onClick={() => setStage('edit')} disabled={busy}>
                Back
              </button>
              <button type="button" className="fl-btn fl-btn--primary" onClick={() => void submit()} disabled={busy || !!conflict} data-autofocus>
                {busy ? 'Working…' : 'Confirm'}
              </button>
            </>
          )}
        </>
      }
    >
      {stage === 'edit' && (
        <>
          {flat ? (
            <Notice tone="ok">Account is flat with no working orders: strategy and phase can change now.</Notice>
          ) : (
            <Notice tone="warn">
              Not flat: {notFlatReason(a)}. A strategy or phase change will be refused (409) until the account is
              flattened; path, class and enabled still apply.
            </Notice>
          )}

          <fieldset className="fl-fieldset">
            <legend className="fl-field__label">Strategy</legend>
            <div className="fl-radios">
              {STRATEGIES.map((s) => (
                <label key={s} className={`fl-radio ${draft.strategy === s ? 'is-selected' : ''}`.trim()}>
                  <input
                    type="radio"
                    name={`strategy-${id}`}
                    value={s}
                    checked={draft.strategy === s}
                    onChange={() => update('strategy', s)}
                    data-autofocus={s === draft.strategy ? true : undefined}
                  />
                  <span className="fl-radio__body">
                    <Chip tone={strategyTone(s)}>{s}</Chip>
                    <span className="fl-radio__desc">{STRATEGY_DESCRIPTIONS[s]}</span>
                  </span>
                </label>
              ))}
            </div>
          </fieldset>

          <div className="fl-form-grid">
            <Field label="Mode" htmlFor={`mode-${id}`} hint="Set by tss.mode in engine.properties; not changeable here.">
              <select id={`mode-${id}`} className="fl-select" value={a.mode} disabled aria-readonly="true">
                <option value="LIVE">LIVE</option>
                <option value="SHADOW">SHADOW</option>
              </select>
            </Field>
            <Field label="Phase" htmlFor={`phase-${id}`} hint="Changing phase resets phase profit to $0.">
              <select id={`phase-${id}`} className="fl-select" value={draft.phase} onChange={(e) => update('phase', e.target.value as AccountPhase)}>
                <option value="EVAL">EVAL</option>
                <option value="FUNDED">FUNDED</option>
              </select>
            </Field>
            <Field label="Payout path" htmlFor={`path-${id}`} hint="Informs the payout tracker and funded day limits only.">
              <select id={`path-${id}`} className="fl-select" value={draft.path} onChange={(e) => update('path', e.target.value as PayoutPath)}>
                <option value="STANDARD">STANDARD</option>
                <option value="CONSISTENCY">CONSISTENCY</option>
              </select>
            </Field>
            <Field
              label="Account class"
              htmlFor={`class-${id}`}
              hint={
                classNeedsSimulated
                  ? policyOk
                    ? 'Combine / XFA: allowed by the current access policy (SIMULATED).'
                    : 'Combine / XFA need Account access = Practice + eval/funded. Until then the guard refuses this account at boot.'
                  : 'Practice accounts trade under the default guard policy.'
              }
            >
              <select id={`class-${id}`} className="fl-select" value={draft.accountClass} onChange={(e) => update('accountClass', e.target.value as AccountClass)}>
                <option value="PRACTICE">PRACTICE</option>
                <option value="COMBINE">COMBINE (eval)</option>
                <option value="XFA">XFA (funded)</option>
              </select>
            </Field>
            <Field label="Enabled" htmlFor={`enabled-${id}`} hint="Disabled accounts take no entries; the interlock still tracks them.">
              <label className="fl-switch" htmlFor={`enabled-${id}`}>
                <input id={`enabled-${id}`} type="checkbox" checked={draft.enabled} onChange={(e) => update('enabled', e.target.checked)} />
                <span>{draft.enabled ? 'Enabled' : 'Disabled'}</span>
              </label>
            </Field>
          </div>

          <section className="fl-consequences" aria-label="Interlock consequences">
            <h4 className="fl-field__label">Interlock consequences</h4>
            <ul>
              {consequences.map((line) => (
                <li key={line}>{line}</li>
              ))}
              <li>Takes effect on the next decision tick, never mid-order. Written to the change log.</li>
            </ul>
          </section>
        </>
      )}

      {stage === 'review' && (
        <>
          <table className="fl-table fl-table--diff">
            <caption className="fl-sr-only">Changes to apply</caption>
            <thead>
              <tr>
                <th scope="col">Field</th>
                <th scope="col">Before</th>
                <th scope="col">After</th>
              </tr>
            </thead>
            <tbody>
              {(Object.keys(patch) as (keyof AccountPatch)[]).map((k) => (
                <tr key={k}>
                  <th scope="row">{FIELD_LABEL[k as keyof Draft] ?? k}</th>
                  <td>{String(a[k])}</td>
                  <td>
                    <strong>{String(patch[k])}</strong>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          {needsFlat && !flat && !conflict && (
            <Notice tone="warn">The engine will refuse this while {notFlatReason(a)}. Expect a 409 unless the position closed meanwhile.</Notice>
          )}
          {conflict && (
            <Notice tone="danger" role="alert">
              <strong>Refused (409):</strong> {conflict}
              <div className="fl-row fl-row--gap-top">
                <TwoStepButton
                  label="Flatten, then switch"
                  confirmLabel={`Confirm: close ${a.key} at market, then apply`}
                  variant="danger"
                  onConfirm={flattenThenSwitch}
                  busy={busy}
                />
              </div>
            </Notice>
          )}
          {error && <Notice tone="danger">{error}</Notice>}
        </>
      )}

      {stage === 'done' && (
        <Notice tone="ok">
          Applied to {a.key}. The engine picks it up on the next decision tick; the change log has the entry.
        </Notice>
      )}
    </Dialog>
  )
}

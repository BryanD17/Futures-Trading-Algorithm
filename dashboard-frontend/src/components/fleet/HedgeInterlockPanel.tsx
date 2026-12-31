import { useMemo, useState } from 'react'
import type { AccountView, HedgeEvent, HedgeEventKind, HedgeStatus } from '../../types/fleet'
import { FleetApi, toFleetError } from '../../services/fleetApi'
import { ago, clock, interlockLabel, interlockLight } from './fleetLogic'
import { Chip, Mono, Notice, Panel, TwoStepButton } from './ui'
import type { Tone } from './ui'

export interface HedgeInterlockPanelProps {
  hedge: HedgeStatus | null
  events: HedgeEvent[]
  accounts: AccountView[]
  now: number
  controlsLocked: boolean
  onAcknowledged: (next: HedgeStatus) => void
}

const KIND_TONE: Record<HedgeEventKind, Tone> = {
  HEDGE_BLOCK: 'warn',
  HEDGE_DETECTED: 'neg',
  SAME_SIDE: 'info',
  STALE: 'warn',
  AUTO_FLATTEN: 'neg',
  ACK: 'pos',
}

const DEFAULT_SETTINGS = { groups: [['MNQ', 'NQ'], ['MES', 'ES']], reconcileSeconds: 30, autoFlatten: true }

interface LedgerRow {
  accountId: string
  label: string
  managed: boolean
  root: string
  side: string
  qty: number
}

export default function HedgeInterlockPanel({ hedge, events, accounts, now, controlsLocked, onAcknowledged }: HedgeInterlockPanelProps) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const light = interlockLight(hedge, events, now)

  // Every account under the login: managed ones from /api/accounts (flat or
  // not) plus any unmanaged id the ledger reports (hand trading).
  const rows = useMemo<LedgerRow[]>(() => {
    const byId = new Map<string, LedgerRow>()
    for (const a of accounts) {
      byId.set(a.id, {
        accountId: a.id,
        label: `${a.key} · ${a.displayName}`,
        managed: true,
        root: a.position?.symbol ?? '—',
        side: a.position?.side ?? 'flat',
        qty: a.position?.qty ?? 0,
      })
    }
    for (const p of hedge?.positions ?? []) {
      const existing = byId.get(p.accountId)
      if (existing) {
        existing.root = p.root
        existing.side = p.side
        existing.qty = p.qty
        existing.managed = p.managed
      } else {
        byId.set(p.accountId, {
          accountId: p.accountId,
          label: p.managed ? p.accountId : `${p.accountId} (not engine-managed)`,
          managed: p.managed,
          root: p.root,
          side: p.side,
          qty: p.qty,
        })
      }
    }
    return Array.from(byId.values())
  }, [accounts, hedge])

  const settings = hedge?.settings ?? DEFAULT_SETTINGS
  const settingsReported = Boolean(hedge?.settings)

  const acknowledge = async () => {
    setBusy(true)
    setError(null)
    try {
      const next = await FleetApi.acknowledgeHedge()
      onAcknowledged(next)
    } catch (err) {
      setError(toFleetError(err).reason)
    } finally {
      setBusy(false)
    }
  }

  const sorted = useMemo(() => (Array.isArray(events) ? [...events] : []).sort((x, y) => Date.parse(y.at) - Date.parse(x.at)), [events])

  return (
    <Panel
      title={
        <span className="fl-row">
          Hedge interlock
          <span className={`fl-light fl-light--${light} fl-light--inline`} aria-label={`State: ${interlockLabel(light, hedge)}`}>
            <span className="fl-light__lamp" aria-hidden="true" />
            <span className="fl-light__state">{interlockLabel(light, hedge)}</span>
          </span>
        </span>
      }
      subtitle={hedge ? <>{hedge.ledgerAgeSeconds == null ? 'Ledger never reconciled' : <>Ledger reconciled <Mono>{Math.round(hedge.ledgerAgeSeconds)}s</Mono> ago</>} · {hedge.blocksToday} block{hedge.blocksToday === 1 ? '' : 's'} today</> : 'No ledger status from the engine'}
      tone={light === 'red' ? 'danger' : light === 'amber' ? 'warn' : undefined}
      className="fl-hedge"
      labelledBy="fl-hedge-heading"
      footer={<span className="fl-asof">Positions from the fleet ledger · as of {clock(now)}</span>}
    >
      {hedge?.detected || hedge?.pausedForHedge ? (
        <div className="fl-hedge__banner" role="alert">
          <div>
            <strong>Hedge detected.</strong>{' '}
            {hedge.lastEvent?.kind === 'HEDGE_DETECTED' || hedge.lastEvent?.kind === 'AUTO_FLATTEN'
              ? `${hedge.lastEvent.text}.`
              : 'Opposing positions in one correlation group across accounts.'}{' '}
            Engine-managed positions were flattened; new entries on every engine account stay paused until you
            acknowledge.
          </div>
          <div className="fl-row">
            <TwoStepButton
              label="Acknowledge"
              confirmLabel="Confirm: acknowledge and allow entries"
              variant="danger"
              onConfirm={acknowledge}
              busy={busy}
              disabled={controlsLocked}
              disabledReason="Topstep LIVE is off (live.enabled=false): returns 403"
            />
          </div>
        </div>
      ) : null}
      {hedge?.stale && !hedge.detected && (
        <Notice tone="warn">
          Ledger stale: {hedge.ledgerAgeSeconds == null ? 'never reconciled' : <>last reconcile {Math.round(hedge.ledgerAgeSeconds)} s ago</>} (limit {2 * settings.reconcileSeconds} s). Entries are
          blocked until the next successful reconcile; exits are never blocked.
        </Notice>
      )}
      {error && <Notice tone="danger">{error}</Notice>}

      <div className="fl-hedge__grid">
        <div>
          <h4 className="fl-label">Ledger (every account under the login)</h4>
          <div className="fl-table-wrap">
          <table className="fl-table fl-table--ledger">
            <thead>
              <tr>
                <th scope="col">Account</th>
                <th scope="col">Managed</th>
                <th scope="col">Root</th>
                <th scope="col">Side</th>
                <th scope="col" className="fl-num-col">Qty</th>
              </tr>
            </thead>
            <tbody>
              {rows.length === 0 && (
                <tr>
                  <td colSpan={5} className="fl-muted">No accounts reported.</td>
                </tr>
              )}
              {rows.map((r) => (
                <tr key={r.accountId} className={r.managed ? '' : 'fl-table__row--unmanaged'}>
                  <td>
                    <span>{r.label}</span>
                    <br />
                    <Mono className="fl-muted fl-small">{r.accountId}</Mono>
                  </td>
                  <td>{r.managed ? 'yes' : <Chip tone="warn">no</Chip>}</td>
                  <td><Mono>{r.root}</Mono></td>
                  <td>
                    {r.side === 'flat' ? <span className="fl-muted">flat</span> : <Chip tone={r.side === 'LONG' ? 'pos' : 'neg'}>{r.side}</Chip>}
                  </td>
                  <td className="fl-num-col"><Mono>{r.qty || '—'}</Mono></td>
                </tr>
              ))}
            </tbody>
          </table>
          </div>

          <h4 className="fl-label fl-gap-top">Settings</h4>
          <dl className="fl-kv-grid fl-kv-grid--3">
            <div className="fl-kv">
              <dt className="fl-kv__label">Correlation groups</dt>
              <dd className="fl-kv__value"><Mono>{settings.groups.map((g) => g.join('/')).join(' · ')}</Mono></dd>
            </div>
            <div className="fl-kv">
              <dt className="fl-kv__label">Reconcile every</dt>
              <dd className="fl-kv__value"><Mono>{settings.reconcileSeconds} s</Mono> <span className="fl-muted fl-small">(stale after {2 * settings.reconcileSeconds} s)</span></dd>
            </div>
            <div className="fl-kv">
              <dt className="fl-kv__label">Auto-flatten on detect</dt>
              <dd className="fl-kv__value">{settings.autoFlatten ? 'on' : 'off'}</dd>
            </div>
          </dl>
          {!settingsReported && <p className="fl-muted fl-small">Spec defaults shown; the engine did not report hedge settings.</p>}
        </div>

        <div>
          <h4 className="fl-label">Events</h4>
          {sorted.length === 0 ? (
            <p className="fl-muted">No interlock events yet.</p>
          ) : (
            <ol className="fl-timeline" aria-label="Interlock events, newest first">
              {sorted.map((e, i) => (
                <li key={`${e.at}-${e.kind}-${i}`} className={`fl-timeline__item fl-timeline__item--${KIND_TONE[e.kind]}`}>
                  <div className="fl-timeline__meta">
                    <Chip tone={KIND_TONE[e.kind]}>{e.kind}</Chip>
                    <Mono className="fl-muted fl-small" title={e.at}>{clock(e.at)} · {ago(e.at, now)}</Mono>
                  </div>
                  <div className="fl-timeline__text">
                    {e.text}
                    <span className="fl-muted fl-small">
                      {' '}· {e.account}{e.otherAccount ? ` vs ${e.otherAccount}` : ''}{e.root ? ` · ${e.root}` : ''}{e.side ? ` ${e.side}` : ''}
                    </span>
                  </div>
                </li>
              ))}
            </ol>
          )}
        </div>
      </div>
    </Panel>
  )
}

import { useMemo } from 'react'
import type { AccountView, HedgeEvent, StrategyDay, StrategyKind, StrategyLeg } from '../../types/fleet'
import { ET, clock, money, price, strategyTone, windowsAt, zonedTime } from './fleetLogic'
import { Chip, Mono, Panel } from './ui'
import type { Tone } from './ui'

export interface StrategyTileProps {
  strategy: Exclude<StrategyKind, 'NONE'>
  day: StrategyDay | null
  /** true once GET /api/strategies/today answered 404. */
  feedUnavailable: boolean
  accounts: AccountView[]
  events: HedgeEvent[]
  now: number
}

const OUTCOME_TONE: Record<StrategyLeg['outcome'], Tone> = {
  TARGET: 'pos',
  STOP: 'neg',
  OPEN: 'info',
  SKIPPED: 'neutral',
  BLOCKED: 'warn',
  TIMEOUT: 'neutral',
}

const TITLE: Record<Exclude<StrategyKind, 'NONE'>, string> = {
  MM: 'MM today · Momentum Mix',
  TSS: 'TSS today · Tri-Session Scalp',
}

/**
 * Spec 7.6. Decisions, legs/trades, shadow results (TSS) and the operating-
 * window clock for one strategy. Blocked legs are amber. When the engine
 * build has no /api/strategies/today the tile falls back to what the account
 * cards and the hedge events already carry, and says so.
 */
export default function StrategyTile({ strategy, day, feedUnavailable, accounts, events, now }: StrategyTileProps) {
  const assigned = accounts.filter((a) => a.strategy === strategy)
  const et = zonedTime(new Date(now), ET)

  const windows = useMemo(
    () => (day ? day.windows.map((w) => ({ strategy, ...w })) : []),
    [day, strategy],
  )
  const live = windowsAt(et.minutes, windows).live

  // Fallback feed: decisions from the cards, blocked legs from hedge events.
  const fallbackDecisions = assigned
    .filter((a) => a.lastDecision)
    .map((a) => ({ at: a.lastDecision!.at, account: a.key, text: a.lastDecision!.text }))
  const fallbackBlocked = events.filter((e) => e.kind === 'HEDGE_BLOCK' && assigned.some((a) => a.key === e.account))

  const decisions = day ? day.decisions : fallbackDecisions
  const legs = day ? day.legs : []
  const shadowLegs = legs.filter((l) => l.shadow && (l.outcome === 'TARGET' || l.outcome === 'STOP' || l.outcome === 'TIMEOUT'))
  const shadowNet = shadowLegs.reduce((s, l) => s + (l.pnl ?? 0), 0)
  const wins = shadowLegs.filter((l) => l.outcome === 'TARGET').length

  return (
    <Panel
      className={`fl-tile fl-tile--${strategy.toLowerCase()}`}
      title={
        <span className="fl-row">
          <Chip tone={strategyTone(strategy)}>{strategy}</Chip>
          {TITLE[strategy]}
        </span>
      }
      subtitle={
        assigned.length ? (
          <>Assigned: {assigned.map((a) => `${a.key} (${a.mode})`).join(', ')}</>
        ) : (
          <span className="fl-muted">No account assigned</span>
        )
      }
      footer={
        <span className="fl-asof">
          Gross of commissions · {day ? <>engine snapshot {clock(day.asOf)}</> : <>as of {clock(now)}</>}
        </span>
      }
    >
      <div className="fl-tile__windows" aria-label="Operating windows">
        {(day ? day.windows : []).map((w) => {
          const isLive = live.some((l) => l.label === w.label)
          return (
            <span key={w.label} className={`fl-window-pill ${isLive ? 'is-live' : ''} ${w.enabled ? '' : 'is-off'}`.trim()} title={w.enabled ? undefined : 'disabled (overlaps MM hours)'}>
              <span className="fl-window-pill__dot" aria-hidden="true" />
              <span>{w.label}</span>
              <Mono className="fl-small">{w.startEt}–{w.endEt} ET</Mono>
              {isLive && <Chip tone={strategyTone(strategy)}>live</Chip>}
              {!w.enabled && <span className="fl-sr-only">disabled</span>}
            </span>
          )
        })}
        {!day && <span className="fl-muted fl-small">Windows: see the header clock.</span>}
      </div>

      {feedUnavailable && !day && (
        <p className="fl-muted fl-small">
          This engine build does not serve <code>GET /api/strategies/today</code>; showing each account&rsquo;s last
          decision and blocked legs from the hedge events.
        </p>
      )}

      <h4 className="fl-label">Decisions</h4>
      {decisions.length === 0 ? (
        <p className="fl-muted">No decisions yet today.</p>
      ) : (
        <ul className="fl-decisions">
          {decisions.map((d, i) => (
            <li key={`${d.at}-${i}`}>
              <Mono className="fl-muted fl-small">{clock(d.at)}</Mono> <span className="fl-account__key">{d.account}</span> {d.text}
            </li>
          ))}
        </ul>
      )}

      <h4 className="fl-label fl-gap-top">{strategy === 'TSS' ? 'Legs' : 'Trades'}</h4>
      {day ? (
        legs.length === 0 ? (
          <p className="fl-muted">None yet today.</p>
        ) : (
          <div className="fl-table-wrap">
            <table className="fl-table fl-table--legs">
              <thead>
                <tr>
                  <th scope="col">Time</th>
                  <th scope="col">Acct</th>
                  <th scope="col">Window</th>
                  <th scope="col">Side</th>
                  <th scope="col" className="fl-num-col">Qty</th>
                  <th scope="col" className="fl-num-col">Entry</th>
                  <th scope="col" className="fl-num-col">Exit</th>
                  <th scope="col" className="fl-num-col">P&amp;L</th>
                  <th scope="col">Outcome</th>
                </tr>
              </thead>
              <tbody>
                {legs.map((l, i) => (
                  <tr key={`${l.at}-${i}`} className={l.outcome === 'BLOCKED' ? 'fl-table__row--blocked' : ''} title={l.note}>
                    <td><Mono>{clock(l.at)}</Mono></td>
                    <td><span className="fl-account__key">{l.account}</span></td>
                    <td>{l.window}</td>
                    <td>{l.side ? <Chip tone={l.side === 'LONG' ? 'pos' : 'neg'}>{l.side}</Chip> : <span className="fl-muted">—</span>}</td>
                    <td className="fl-num-col"><Mono>{l.qty || '—'}</Mono></td>
                    <td className="fl-num-col"><Mono>{price(l.entry)}</Mono></td>
                    <td className="fl-num-col"><Mono>{price(l.exit)}</Mono></td>
                    <td className="fl-num-col"><Mono className={l.pnl === null ? '' : l.pnl >= 0 ? 'fl-tone-pos' : 'fl-tone-neg'}>{money(l.pnl, { signed: true })}</Mono></td>
                    <td>
                      <Chip tone={OUTCOME_TONE[l.outcome]}>{l.outcome}{l.shadow ? ' · shadow' : ''}</Chip>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )
      ) : fallbackBlocked.length > 0 ? (
        <ul className="fl-decisions">
          {fallbackBlocked.map((e, i) => (
            <li key={`${e.at}-${i}`} className="fl-tone-warn">
              <Mono className="fl-muted fl-small">{clock(e.at)}</Mono> <Chip tone="warn">BLOCKED</Chip> {e.text}
            </li>
          ))}
        </ul>
      ) : (
        <p className="fl-muted">No leg feed.</p>
      )}

      {strategy === 'TSS' && day && (
        <div className="fl-shadow" aria-label="Shadow results">
          <h4 className="fl-label fl-gap-top">Shadow results</h4>
          {shadowLegs.length === 0 ? (
            <p className="fl-muted">No completed shadow legs today.</p>
          ) : (
            <dl className="fl-kv-grid fl-kv-grid--3">
              <div className="fl-kv">
                <dt className="fl-kv__label">Legs closed</dt>
                <dd className="fl-kv__value"><Mono>{shadowLegs.length}</Mono></dd>
              </div>
              <div className="fl-kv">
                <dt className="fl-kv__label">Target / stop</dt>
                <dd className="fl-kv__value"><Mono>{wins} / {shadowLegs.length - wins}</Mono></dd>
              </div>
              <div className="fl-kv">
                <dt className="fl-kv__label">Simulated net</dt>
                <dd className="fl-kv__value"><Mono className={shadowNet >= 0 ? 'fl-tone-pos' : 'fl-tone-neg'}>{money(shadowNet, { signed: true })}</Mono></dd>
              </div>
            </dl>
          )}
          <p className="fl-muted fl-small">Same fill rules as the backtest: stop and target in one candle counts as a stop.</p>
        </div>
      )}
    </Panel>
  )
}

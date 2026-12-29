import { useState } from 'react'
import type { AccountView } from '../../types/fleet'
import { PHONE_QUERY, useMediaQuery } from '../../hooks/useMediaQuery'
import { useNow } from '../../hooks/useNow'
import { useFleet } from './useFleet'
import FleetHeader from './FleetHeader'
import AccountCard from './AccountCard'
import AssignStrategyDialog from './AssignStrategyDialog'
import HedgeInterlockPanel from './HedgeInterlockPanel'
import PayoutTracker from './PayoutTracker'
import StrategyTile from './StrategyTile'
import ChangeLog from './ChangeLog'
import { Notice } from './ui'
import { clock } from './fleetLogic'
import './fleet.css'

/**
 * The Accounts view (spec section 7). Landing view when the engine runs more
 * than one account; otherwise a tab next to Overview. Everything renders from
 * useFleet(); the controls write through fleetApi and apply the returned view
 * optimistically until the next poll or WS frame.
 */
export default function FleetView() {
  const fleet = useFleet()
  const now = useNow(1000)
  const phone = useMediaQuery(PHONE_QUERY)
  const [assigning, setAssigning] = useState<AccountView | null>(null)

  const accounts = fleet.accounts ?? []
  const controlsLocked = fleet.engine ? !fleet.engine.liveEnabled : false
  const pausedForHedge = Boolean(fleet.hedge?.pausedForHedge)

  const dayFor = (s: 'MM' | 'TSS') => fleet.strategies?.find((d) => d.strategy === s) ?? null

  return (
    <div className={`fleet ${phone ? 'fleet--phone' : ''}`.trim()} data-layout={phone ? 'stack' : 'desktop'}>
      <FleetHeader
        accounts={accounts}
        hedge={fleet.hedge}
        events={fleet.events}
        access={fleet.access}
        engine={fleet.engine}
        strategies={fleet.strategies}
        now={now}
        phone={phone}
        onAccountsChanged={fleet.applyAccount}
        onAccessChanged={fleet.applyAccess}
        onRefresh={fleet.refresh}
      />

      {pausedForHedge || fleet.hedge?.detected ? (
        <div className="fl-hedge-top" role="alert">
          <span>
            <strong>Hedge detected.</strong> Engine-managed positions were flattened and new entries are paused on every
            account until acknowledged.
          </span>
          <a href="#fl-hedge-heading">Go to the interlock panel to acknowledge</a>
        </div>
      ) : null}

      {fleet.error && (
        <Notice tone="danger">
          Account feed unavailable: {fleet.error.reason}
          {fleet.updatedAt ? <> · showing data from {clock(fleet.updatedAt)}</> : null}
        </Notice>
      )}
      {controlsLocked && (
        <Notice tone="warn">
          Topstep LIVE is off (<code>live.enabled=false</code>): every control on this page returns 403 until it is
          enabled in engine.properties. The view stays read-only.
        </Notice>
      )}

      {fleet.loading && !fleet.accounts ? (
        <p className="fl-loading" role="status">Loading fleet…</p>
      ) : accounts.length === 0 ? (
        <Notice tone="info">No accounts reported by the engine (GET /api/accounts returned an empty list).</Notice>
      ) : (
        <>
          <section className="fl-grid fl-grid--cards" aria-label="Accounts">
            {accounts.map((a) => (
              <AccountCard
                key={a.key}
                account={a}
                now={now}
                controlsLocked={controlsLocked}
                pausedForHedge={pausedForHedge}
                onAssign={setAssigning}
                onChanged={fleet.applyAccount}
              />
            ))}
          </section>

          <HedgeInterlockPanel
            hedge={fleet.hedge}
            events={fleet.events}
            accounts={accounts}
            now={now}
            controlsLocked={controlsLocked}
            onAcknowledged={(next) => {
              fleet.applyHedge(next)
              void fleet.refresh()
            }}
          />

          <section className="fl-grid fl-grid--2" aria-label="Strategies">
            <StrategyTile strategy="MM" day={dayFor('MM')} feedUnavailable={fleet.strategiesUnavailable} accounts={accounts} events={fleet.events} now={now} />
            <StrategyTile strategy="TSS" day={dayFor('TSS')} feedUnavailable={fleet.strategiesUnavailable} accounts={accounts} events={fleet.events} now={now} />
          </section>

          <section className="fl-grid fl-grid--2" aria-label="Payout trackers">
            {accounts.map((a) => (
              <PayoutTracker key={a.key} account={a} now={now} controlsLocked={controlsLocked} onChanged={fleet.applyAccount} />
            ))}
          </section>

          <ChangeLog changes={fleet.changes} now={now} />
        </>
      )}

      <AssignStrategyDialog
        open={assigning !== null}
        account={assigning ? accounts.find((a) => a.key === assigning.key) ?? assigning : null}
        accounts={accounts}
        access={fleet.access}
        controlsLocked={controlsLocked}
        onClose={() => setAssigning(null)}
        onChanged={(next) => {
          fleet.applyAccount(next)
          void fleet.refresh()
        }}
      />
    </div>
  )
}

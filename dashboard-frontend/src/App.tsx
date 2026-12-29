import { useState, useEffect } from 'react'
import './App.css'
import Overview from './components/Overview'
import Positions from './components/Positions'
import Trades from './components/Trades'
import Risk from './components/Risk'
import Journal from './components/Journal'
import Controls from './components/Controls'
import PhaseTracker from './components/PhaseTracker'
import PassProbabilityGauge from './components/PassProbabilityGauge'
import EquityFanChart from './components/EquityFanChart'
import SimulatorView from './components/SimulatorView'
import ChallengeEconomicsPanel from './components/ChallengeEconomicsPanel'
import SetupPanel from './components/SetupPanel'
import BotChart from './components/BotChart'
import FleetView from './components/fleet/FleetView'
import { StatusService } from './services/api'
import { FleetApi } from './services/fleetApi'

/** The real mode, from GET /api/status. */
function bannerText(status: any): string {
  if (!status) return 'Engine not reachable'
  if (status.mode === 'LIVE') {
    if (status.status === 'STARTING') return 'LIVE — Topstep connected, loading history (not trading yet)'
    if (status.status === 'RUNNING') return 'LIVE — trading your Topstep account'
    if (status.status === 'PAUSED') return 'LIVE — paused, no new trades'
  }
  if (status.mode === 'SIM' && status.status !== 'STOPPED') return 'Simulation — no real orders'
  return status.liveEnabled
    ? 'Stopped — Topstep LIVE is enabled'
    : 'Research mode — Topstep LIVE is off (live.enabled=false)'
}

/**
 * V8: the Accounts (fleet) view is the landing view when the engine runs more
 * than one account; with one account the existing Overview stays the landing
 * view and Fleet is a tab. Decided once at mount from GET /api/accounts; an
 * unreachable or pre-V8 backend keeps today's behaviour.
 */
function useLandingTab(setActiveTab: (tab: string) => void): boolean {
  const [decided, setDecided] = useState(false)
  useEffect(() => {
    let cancelled = false
    // Bound the wait so a hung backend never blanks the page: after 2.5 s the
    // Overview renders and the fleet answer, if it ever comes, is ignored.
    const deadline = window.setTimeout(() => setDecided(true), 2500)
    FleetApi.getAccounts()
      .then(accounts => {
        if (!cancelled && Array.isArray(accounts) && accounts.length > 1) setActiveTab('fleet')
      })
      .catch(() => {
        /* single-account or pre-V8 backend: Overview stays the landing view */
      })
      .finally(() => {
        if (!cancelled) setDecided(true)
      })
    return () => {
      cancelled = true
      window.clearTimeout(deadline)
    }
  }, [setActiveTab])
  return decided
}

function App() {
  const [activeTab, setActiveTab] = useState('overview')
  const [status, setStatus] = useState<any>(null)
  const landingDecided = useLandingTab(setActiveTab)

  useEffect(() => {
    // An unreachable engine must not keep showing its last known mode.
    const onError = (err: unknown) => {
      console.error('Failed to fetch status:', err)
      setStatus(null)
    }
    // Fetch initial status
    StatusService.getStatus()
      .then(data => setStatus(data))
      .catch(onError)

    // Poll status every 5 seconds
    const interval = setInterval(() => {
      StatusService.getStatus()
        .then(data => setStatus(data))
        .catch(onError)
    }, 5000)

    return () => clearInterval(interval)
  }, [])

  return (
    <div className="app">
      <header className="header">
        <h1>Topstep Trading Dashboard</h1>
        {status && status.mode && (
          <div className="status-badge">
            <span className={`status-indicator ${status.mode.toLowerCase()}`}></span>
            {status.mode}
          </div>
        )}
      </header>

      <div className="research-banner" role="status">
        {bannerText(status)}
      </div>

      <nav className="tabs">
        <button
          className={activeTab === 'fleet' ? 'active' : ''}
          onClick={() => setActiveTab('fleet')}
        >
          Accounts
        </button>
        <button
          className={activeTab === 'overview' ? 'active' : ''}
          onClick={() => setActiveTab('overview')}
        >
          Overview
        </button>
        <button
          className={activeTab === 'setup' ? 'active' : ''}
          onClick={() => setActiveTab('setup')}
        >
          Setup
        </button>
        <button
          className={activeTab === 'botchart' ? 'active' : ''}
          onClick={() => setActiveTab('botchart')}
        >
          Bot Chart
        </button>
        <button
          className={activeTab === 'positions' ? 'active' : ''}
          onClick={() => setActiveTab('positions')}
        >
          Positions
        </button>
        <button
          className={activeTab === 'trades' ? 'active' : ''}
          onClick={() => setActiveTab('trades')}
        >
          Trades
        </button>
        <button
          className={activeTab === 'risk' ? 'active' : ''}
          onClick={() => setActiveTab('risk')}
        >
          Risk
        </button>
        <button
          className={activeTab === 'journal' ? 'active' : ''}
          onClick={() => setActiveTab('journal')}
        >
          Journal
        </button>
        <button
          className={activeTab === 'simulator' ? 'active' : ''}
          onClick={() => setActiveTab('simulator')}
        >
          Simulator
        </button>
        <button
          className={activeTab === 'economics' ? 'active' : ''}
          onClick={() => setActiveTab('economics')}
        >
          Economics
        </button>
      </nav>

      <main className="content">
        {!landingDecided ? null : activeTab === 'fleet' ? (
          <FleetView />
        ) : (
          <>
            <Controls />
            <PhaseTracker />
            <PassProbabilityGauge />
          </>
        )}
        {landingDecided && activeTab === 'overview' && (
          <>
            <EquityFanChart />
            <Overview />
          </>
        )}
        {activeTab === 'setup' && <SetupPanel />}
        {activeTab === 'botchart' && <BotChart />}
        {activeTab === 'positions' && <Positions />}
        {activeTab === 'trades' && <Trades />}
        {activeTab === 'risk' && <Risk />}
        {activeTab === 'journal' && <Journal />}
        {activeTab === 'simulator' && <SimulatorView />}
        {activeTab === 'economics' && <ChallengeEconomicsPanel />}
      </main>
    </div>
  )
}

export default App

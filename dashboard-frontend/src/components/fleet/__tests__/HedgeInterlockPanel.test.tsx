import { useState } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import HedgeInterlockPanel from '../HedgeInterlockPanel'
import { FleetApi } from '../../../services/fleetApi'
import type { HedgeStatus } from '../../../types/fleet'
import { account, flatAccount, hedgeEvent, hedgeStatus } from './fixtures'

vi.mock('../../../services/fleetApi', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../../services/fleetApi')>()
  return { ...actual, FleetApi: { ...actual.FleetApi, acknowledgeHedge: vi.fn() } }
})
const acknowledgeHedge = vi.mocked(FleetApi.acknowledgeHedge)

const NOW = Date.parse('2026-12-28T20:00:00Z')
const manualId = 'PRAC-V2-50K-C'

function Harness({ initial }: { initial: HedgeStatus }) {
  const [hedge, setHedge] = useState<HedgeStatus>(initial)
  return (
    <HedgeInterlockPanel
      hedge={hedge}
      events={[hedgeEvent({ kind: 'HEDGE_DETECTED', at: '2026-12-28T19:59:00Z', text: 'opposing MNQ' })]}
      accounts={[account(), flatAccount()]}
      now={NOW}
      controlsLocked={false}
      onAcknowledged={setHedge}
    />
  )
}

describe('HedgeInterlockPanel', () => {
  beforeEach(() => acknowledgeHedge.mockReset())

  it('shows the red banner when detected; Acknowledge (two-step) calls the endpoint and clears it', async () => {
    const user = userEvent.setup()
    const detected = hedgeStatus({
      detected: true,
      pausedForHedge: true,
      positions: [{ accountId: manualId, managed: false, root: 'MNQ', side: 'SHORT', qty: 2 }],
    })
    acknowledgeHedge.mockResolvedValue(hedgeStatus({ detected: false, pausedForHedge: false }))
    render(<Harness initial={detected} />)

    expect(screen.getByRole('alert')).toHaveTextContent('Hedge detected')
    await user.click(screen.getByRole('button', { name: 'Acknowledge' }))
    expect(acknowledgeHedge).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: /Confirm: acknowledge/ }))
    await waitFor(() => expect(acknowledgeHedge).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
    expect(screen.queryByRole('button', { name: 'Acknowledge' })).not.toBeInTheDocument()
  })

  it('lists every account under the login, including the unmanaged one', () => {
    render(
      <Harness
        initial={hedgeStatus({ positions: [{ accountId: manualId, managed: false, root: 'MNQ', side: 'SHORT', qty: 2 }] })}
      />,
    )
    const rows = screen.getAllByRole('row').slice(1)
    expect(rows).toHaveLength(3)
    expect(rows[2]).toHaveTextContent('not engine-managed')
    expect(rows[1]).toHaveTextContent('flat')
  })

  it('shows the stale state and the spec defaults when settings are not reported', () => {
    render(<Harness initial={hedgeStatus({ stale: true, ledgerAgeSeconds: 185 })} />)
    expect(screen.getByText(/Ledger stale: last reconcile 185 s ago/)).toBeInTheDocument()
    expect(screen.getByText(/engine did not report hedge settings/)).toBeInTheDocument()
    expect(screen.getByText('MNQ/NQ · MES/ES')).toBeInTheDocument()
  })
})

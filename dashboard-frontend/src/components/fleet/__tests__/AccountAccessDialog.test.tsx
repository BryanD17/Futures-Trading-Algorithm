import { beforeEach, describe, expect, it, vi } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AccountAccessDialog from '../AccountAccessDialog'
import { FleetApi, FleetApiError } from '../../../services/fleetApi'
import { access, account, flatAccount } from './fixtures'

vi.mock('../../../services/fleetApi', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../../services/fleetApi')>()
  return { ...actual, FleetApi: { ...actual.FleetApi, patchAccess: vi.fn(), stopEngine: vi.fn() } }
})
const patchAccess = vi.mocked(FleetApi.patchAccess)
const stopEngine = vi.mocked(FleetApi.stopEngine)

const accounts = [account(), flatAccount({ accountClass: 'COMBINE' })]
const running = { status: 'RUNNING', mode: 'LIVE', liveEnabled: true }

describe('AccountAccessDialog (spec 2.5)', () => {
  beforeEach(() => {
    patchAccess.mockReset()
    stopEngine.mockReset()
  })

  it('widening is three steps: affected accounts -> typed name -> confirm; PATCH carries the name', async () => {
    const user = userEvent.setup()
    const onChanged = vi.fn()
    patchAccess.mockResolvedValue(access({ policy: 'SIMULATED', effectiveAtRestart: true, accountsAffected: ['B'] }))
    render(
      <AccountAccessDialog open onClose={vi.fn()} access={access({ accountsAffected: ['B'] })} accounts={accounts} engine={running} onChanged={onChanged} />,
    )

    // Step 1: which accounts become tradeable
    expect(screen.getByText(/Step 1 of 3/)).toBeInTheDocument()
    expect(screen.getByText('Practice B')).toBeInTheDocument()
    expect(screen.queryByText('Practice A')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Next: type account name' }))

    // Step 2: the typed name must match before Next enables
    expect(screen.getByText(/Step 2 of 3/)).toBeInTheDocument()
    const next = screen.getByRole('button', { name: 'Next: review' })
    expect(next).toBeDisabled()
    await user.type(screen.getByRole('textbox'), 'Practice A')
    expect(next).toBeDisabled()
    await user.clear(screen.getByRole('textbox'))
    await user.type(screen.getByRole('textbox'), 'Practice B')
    expect(next).toBeEnabled()
    expect(patchAccess).not.toHaveBeenCalled()
    await user.click(next)

    // Step 3: confirm
    expect(screen.getByText(/Step 3 of 3/)).toBeInTheDocument()
    expect(screen.getByText('PRACTICE → SIMULATED')).toBeInTheDocument()
    expect(patchAccess).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: 'Confirm: allow eval / funded' }))
    await waitFor(() => expect(patchAccess).toHaveBeenCalledWith({ policy: 'SIMULATED', confirmAccountName: 'Practice B' }))
    expect(onChanged).toHaveBeenCalled()

    // Done: takes effect at restart, Stop-engine offer (two-step)
    expect(await screen.findByText(/Takes effect at the next engine start/)).toBeInTheDocument()
    stopEngine.mockResolvedValue({ status: 'STOPPED', message: 'stopped' })
    await user.click(screen.getByRole('button', { name: 'Stop engine now' }))
    expect(stopEngine).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: 'Confirm: stop engine' }))
    await waitFor(() => expect(stopEngine).toHaveBeenCalledTimes(1))
  })

  it('a 400 from the backend (name mismatch) returns to step 2 with the reason', async () => {
    const user = userEvent.setup()
    patchAccess.mockRejectedValueOnce(new FleetApiError(400, 'confirmAccountName does not match', {}))
    render(
      <AccountAccessDialog open onClose={vi.fn()} access={access({ accountsAffected: ['B'] })} accounts={accounts} engine={running} onChanged={vi.fn()} />,
    )
    await user.click(screen.getByRole('button', { name: 'Next: type account name' }))
    await user.type(screen.getByRole('textbox'), 'PRAC-V2-50K-B')
    await user.click(screen.getByRole('button', { name: 'Next: review' }))
    await user.click(screen.getByRole('button', { name: 'Confirm: allow eval / funded' }))
    expect(await screen.findByText(/Step 2 of 3/)).toBeInTheDocument()
    expect(screen.getByText(/confirmAccountName does not match/)).toBeInTheDocument()
  })

  it('narrowing back to Practice only is one step and stays on its own result', async () => {
    const user = userEvent.setup()
    const onChanged = vi.fn()
    patchAccess.mockResolvedValue(access({ policy: 'PRACTICE' }))
    const { rerender } = render(
      <AccountAccessDialog open onClose={vi.fn()} access={access({ policy: 'SIMULATED' })} accounts={accounts} engine={running} onChanged={onChanged} />,
    )
    await user.click(screen.getByRole('button', { name: 'Back to Practice only' }))
    await waitFor(() => expect(patchAccess).toHaveBeenCalledWith({ policy: 'PRACTICE' }))
    // The parent applies the new policy; the dialog must not flip into the widening flow.
    rerender(
      <AccountAccessDialog open onClose={vi.fn()} access={access({ policy: 'PRACTICE' })} accounts={accounts} engine={running} onChanged={onChanged} />,
    )
    expect(screen.getByText(/Policy is Practice only/)).toBeInTheDocument()
    expect(screen.queryByText(/Step 1 of 3/)).not.toBeInTheDocument()
  })
})

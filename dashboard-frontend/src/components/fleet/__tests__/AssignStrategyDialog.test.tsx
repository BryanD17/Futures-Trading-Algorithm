import { beforeEach, describe, expect, it, vi } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import AssignStrategyDialog from '../AssignStrategyDialog'
import { FleetApi, FleetApiError } from '../../../services/fleetApi'
import { access, account, flatAccount } from './fixtures'

vi.mock('../../../services/fleetApi', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../../services/fleetApi')>()
  return {
    ...actual,
    FleetApi: {
      ...actual.FleetApi,
      patchAccount: vi.fn(),
      flatten: vi.fn(),
    },
  }
})

const patchAccount = vi.mocked(FleetApi.patchAccount)
const flatten = vi.mocked(FleetApi.flatten)

function renderDialog(acct = account()) {
  const onChanged = vi.fn()
  const onClose = vi.fn()
  render(
    <AssignStrategyDialog
      open
      account={acct}
      accounts={[acct, flatAccount()]}
      access={access()}
      controlsLocked={false}
      onClose={onClose}
      onChanged={onChanged}
    />,
  )
  return { onChanged, onClose }
}

describe('AssignStrategyDialog', () => {
  beforeEach(() => {
    patchAccount.mockReset()
    flatten.mockReset()
  })

  it('is a two-step Review -> Confirm and PATCHes only the diff', async () => {
    const user = userEvent.setup()
    patchAccount.mockResolvedValue(flatAccount({ key: 'A', strategy: 'TSS' }))
    const { onChanged } = renderDialog(flatAccount({ key: 'A', strategy: 'MM' }))
    expect(screen.getByText(/Account is flat/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Review changes' })).toBeDisabled()
    await user.click(screen.getByRole('radio', { name: /TSS/ }))
    await user.click(screen.getByRole('button', { name: 'Review changes' }))
    expect(patchAccount).not.toHaveBeenCalled()
    expect(screen.getByRole('table')).toHaveTextContent('Strategy')
    await user.click(screen.getByRole('button', { name: 'Confirm' }))
    await waitFor(() => expect(patchAccount).toHaveBeenCalledWith('A', { strategy: 'TSS' }))
    expect(onChanged).toHaveBeenCalled()
    expect(screen.getByText(/Applied to A/)).toBeInTheDocument()
  })

  it('surfaces a 409 reason and offers "Flatten, then switch", which flattens then retries', async () => {
    const user = userEvent.setup()
    const refused = new FleetApiError(409, 'Account A is not flat: LONG 5 MNQ', { reason: 'Account A is not flat: LONG 5 MNQ' })
    patchAccount.mockRejectedValueOnce(refused).mockResolvedValueOnce(flatAccount({ key: 'A', strategy: 'TSS' }))
    flatten.mockResolvedValue(account({ position: null, workingOrders: 0, status: 'FLAT' }))
    renderDialog(account())

    expect(screen.getByText(/Not flat: LONG 5 MNQ, 1 working order/)).toBeInTheDocument()
    await user.click(screen.getByRole('radio', { name: /TSS/ }))
    await user.click(screen.getByRole('button', { name: 'Review changes' }))
    await user.click(screen.getByRole('button', { name: 'Confirm' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Refused (409)')
    expect(alert).toHaveTextContent('Account A is not flat: LONG 5 MNQ')
    expect(screen.getByRole('button', { name: 'Confirm' })).toBeDisabled()

    // The offer is itself two-step: one click arms, nothing is sent.
    await user.click(screen.getByRole('button', { name: 'Flatten, then switch' }))
    expect(flatten).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: /Confirm: close A at market/ }))

    await waitFor(() => expect(flatten).toHaveBeenCalledWith('A'))
    await waitFor(() => expect(patchAccount).toHaveBeenCalledTimes(2))
    expect(flatten.mock.invocationCallOrder[0]).toBeLessThan(patchAccount.mock.invocationCallOrder[1])
    expect(await screen.findByText(/Applied to A/)).toBeInTheDocument()
  })

  it('shows other errors without the flatten offer', async () => {
    const user = userEvent.setup()
    patchAccount.mockRejectedValueOnce(new FleetApiError(403, 'Topstep LIVE is off', {}))
    renderDialog(flatAccount({ key: 'A', strategy: 'MM' }))
    await user.click(screen.getByRole('radio', { name: /NONE/ }))
    await user.click(screen.getByRole('button', { name: 'Review changes' }))
    await user.click(screen.getByRole('button', { name: 'Confirm' }))
    expect(await screen.findByText(/Topstep LIVE is off/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Flatten, then switch' })).not.toBeInTheDocument()
  })

  it('closes on Escape and traps Tab inside', async () => {
    const user = userEvent.setup()
    const { onClose } = renderDialog(flatAccount({ key: 'A', strategy: 'MM' }))
    const dialog = screen.getByRole('dialog')
    expect(dialog).toHaveAttribute('aria-modal', 'true')
    expect(dialog.contains(document.activeElement)).toBe(true)
    await user.tab()
    expect(dialog.contains(document.activeElement)).toBe(true)
    await user.keyboard('{Escape}')
    expect(onClose).toHaveBeenCalled()
  })
})

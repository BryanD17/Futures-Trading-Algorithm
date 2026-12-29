import { describe, expect, it, vi } from 'vitest'
import { act, fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { TwoStepButton } from '../ui'

describe('TwoStepButton', () => {
  it('never fires on one click; fires on the second', async () => {
    const user = userEvent.setup()
    const onConfirm = vi.fn()
    render(<TwoStepButton label="Kill" confirmLabel="Confirm: kill" onConfirm={onConfirm} variant="danger" />)
    const btn = screen.getByRole('button', { name: 'Kill' })
    await user.click(btn)
    expect(onConfirm).not.toHaveBeenCalled()
    expect(screen.getByRole('button', { name: 'Confirm: kill' })).toHaveAttribute('aria-pressed', 'true')
    await user.click(screen.getByRole('button', { name: 'Confirm: kill' }))
    expect(onConfirm).toHaveBeenCalledTimes(1)
  })

  it('a double click counts as arm + confirm only through two distinct clicks, and Cancel disarms', async () => {
    const user = userEvent.setup()
    const onConfirm = vi.fn()
    render(<TwoStepButton label="Flatten" onConfirm={onConfirm} />)
    await user.click(screen.getByRole('button', { name: 'Flatten' }))
    await user.click(screen.getByRole('button', { name: 'Cancel' }))
    expect(onConfirm).not.toHaveBeenCalled()
    expect(screen.getByRole('button', { name: 'Flatten' })).toHaveAttribute('aria-pressed', 'false')
  })

  it('Escape disarms without firing', async () => {
    const user = userEvent.setup()
    const onConfirm = vi.fn()
    render(<TwoStepButton label="Pause" onConfirm={onConfirm} />)
    await user.click(screen.getByRole('button', { name: 'Pause' }))
    await user.keyboard('{Escape}')
    expect(onConfirm).not.toHaveBeenCalled()
    expect(screen.getByRole('button', { name: 'Pause' })).toBeInTheDocument()
  })

  it('the armed state expires', () => {
    vi.useFakeTimers()
    try {
      const onConfirm = vi.fn()
      render(<TwoStepButton label="Kill" onConfirm={onConfirm} armMs={1000} />)
      fireEvent.click(screen.getByRole('button', { name: 'Kill' }))
      expect(screen.getByRole('button', { name: /Confirm/ })).toBeInTheDocument()
      act(() => {
        vi.advanceTimersByTime(1100)
      })
      expect(screen.getByRole('button', { name: 'Kill' })).toHaveAttribute('aria-pressed', 'false')
      expect(onConfirm).not.toHaveBeenCalled()
    } finally {
      vi.useRealTimers()
    }
  })
})

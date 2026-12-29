import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import FleetView from '../FleetView'
import { FleetApi } from '../../../services/fleetApi'
import { StatusService } from '../../../services/api'
import { tradingWebSocket } from '../../../services/websocket'
import { access, account, flatAccount, hedgeStatus } from './fixtures'

vi.mock('../../../services/fleetApi', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../../services/fleetApi')>()
  return {
    ...actual,
    FleetApi: {
      ...actual.FleetApi,
      getAccounts: vi.fn(),
      getHedgeStatus: vi.fn(),
      getHedgeEvents: vi.fn(),
      getChanges: vi.fn(),
      getAccess: vi.fn(),
      getStrategiesToday: vi.fn(),
    },
  }
})

/** Install a matchMedia that answers max-width queries for a given viewport width. */
function mockViewport(width: number) {
  Object.defineProperty(window, 'innerWidth', { configurable: true, value: width })
  window.matchMedia = (query: string) => {
    const m = /max-width:\s*(\d+)px/.exec(query)
    const matches = m ? width <= Number(m[1]) : false
    return {
      matches,
      media: query,
      onchange: null,
      addEventListener: () => undefined,
      removeEventListener: () => undefined,
      addListener: () => undefined,
      removeListener: () => undefined,
      dispatchEvent: () => false,
    } as MediaQueryList
  }
}

describe('FleetView', () => {
  beforeEach(() => {
    vi.mocked(FleetApi.getAccounts).mockResolvedValue([account(), flatAccount()])
    vi.mocked(FleetApi.getHedgeStatus).mockResolvedValue(hedgeStatus())
    vi.mocked(FleetApi.getHedgeEvents).mockResolvedValue([])
    vi.mocked(FleetApi.getChanges).mockResolvedValue([])
    vi.mocked(FleetApi.getAccess).mockResolvedValue(access())
    vi.mocked(FleetApi.getStrategiesToday).mockResolvedValue([])
    vi.spyOn(StatusService, 'getStatus').mockResolvedValue({ status: 'RUNNING', mode: 'LIVE', timestamp: '', version: 'test', liveEnabled: true } as never)
    vi.spyOn(tradingWebSocket, 'subscribeFleet').mockImplementation(() => () => true)
  })
  afterEach(() => mockViewport(1440))

  it('at 390px switches to the stacked phone layout', async () => {
    mockViewport(390)
    const { container } = render(<FleetView />)
    await screen.findByRole('article', { name: /Account A/ })
    const root = container.querySelector('.fleet')
    expect(root).toHaveAttribute('data-layout', 'stack')
    expect(root).toHaveClass('fleet--phone')
    expect(container.querySelector('.fl-header--phone')).not.toBeNull()
  })

  it('at 1440px uses the desktop layout and renders one card per account', async () => {
    mockViewport(1440)
    const { container } = render(<FleetView />)
    const cards = await screen.findAllByRole('article')
    expect(cards).toHaveLength(2)
    expect(container.querySelector('.fleet')).toHaveAttribute('data-layout', 'desktop')
    expect(within(cards[0]).getByText('MM')).toBeInTheDocument()
    expect(within(cards[1]).getByText('TSS')).toBeInTheDocument()
  })

  it('the stylesheet stacks the card grids to one column under 760px with 44px targets', () => {
    const css = readFileSync(resolve(__dirname, '../fleet.css'), 'utf8')
    const phone = css.slice(css.indexOf('@media (max-width: 760px)'))
    expect(phone).toMatch(/\.fl-grid--cards,\s*\.fl-grid--2\s*\{\s*grid-template-columns:\s*1fr;/)
    expect(css).toMatch(/--fl-touch:\s*44px/)
    expect(css).toMatch(/\.fl-btn\s*\{[^}]*min-height:\s*var\(--fl-touch\)/)
  })
})

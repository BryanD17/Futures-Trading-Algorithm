import { describe, expect, it } from 'vitest'
import { extractFleetFrame } from './websocket'

describe('extractFleetFrame', () => {
  it('reads inline accounts/hedge on the legacy account_update frame', () => {
    const f = extractFleetFrame({ type: 'account_update', balance: 1, accounts: [{ key: 'A' }], hedge: { stale: false } })
    expect(f?.accounts).toHaveLength(1)
    expect(f?.hedge).toEqual({ stale: false })
  })

  it('reads typed frames', () => {
    expect(extractFleetFrame({ type: 'accounts', accounts: [] })?.accounts).toEqual([])
    expect(extractFleetFrame({ type: 'hedge', status: { detected: true } })?.hedge).toEqual({ detected: true })
  })

  it('returns null for frames without fleet payloads', () => {
    expect(extractFleetFrame({ type: 'account_update', balance: 1 })).toBeNull()
    expect(extractFleetFrame('pong')).toBeNull()
  })
})

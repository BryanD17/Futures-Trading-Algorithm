import { describe, expect, it } from 'vitest'
import { asList } from './fleetApi'

describe('asList: Java wraps list endpoints, the mock and spec use bare arrays', () => {
  it('accepts a bare array', () => {
    expect(asList([{ a: 1 }], 'changes')).toEqual([{ a: 1 }])
  })
  it('unwraps {changes: [...]} and {events: [...]}', () => {
    expect(asList({ changes: [{ a: 1 }], count: 1, file: 'x' }, 'changes')).toEqual([{ a: 1 }])
    expect(asList({ events: [], count: 0 }, 'events')).toEqual([])
  })
  it('never throws on an error body, null or a string', () => {
    expect(asList({ status: 'ERROR', message: 'no fleet' }, 'strategies')).toEqual([])
    expect(asList(null, 'changes')).toEqual([])
    expect(asList('oops', 'changes')).toEqual([])
  })
})

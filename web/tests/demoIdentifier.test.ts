import { describe, expect, it } from 'vitest'
import { demoIdentifier } from '../src/lib/demoIdentifier'

describe('demo identifier format', () => {
  it('trims surrounding whitespace without changing the identifier', () => {
    expect(demoIdentifier.parse({ identifier: ' DEMO-0007 ' })).toEqual({ identifier: 'DEMO-0007' })
  })

  it.each(['', '   ', 'DEMO-123', 'DEMO-12345', 'demo-9999', 'DEMO 1234', 'DEMO-12A4'])(
    'rejects %j',
    (identifier) => {
      expect(demoIdentifier.safeParse({ identifier }).success).toBe(false)
    },
  )
})

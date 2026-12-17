import { describe, expect, it } from 'vitest'
import { instantOf, secondsBetween, showDuration, showInstant, wallText } from '../src/lib/time'

describe('the times of the shift', () => {
  it('shows an instant with the clock of the service zone, whatever offset it carries', () => {
    expect(showInstant('2026-12-16T11:00:01-03:00')).toBe('16-12-2026 11:00:01')
    expect(showInstant('2026-12-16T14:00:01Z')).toBe('16-12-2026 11:00:01')
    expect(showInstant('2026-07-01T04:00:00Z')).toBe('01-07-2026 00:00:00')
  })

  it.each([
    [0, '0 min'],
    [59, '0 min 59 s'],
    [60, '1 min'],
    [14400, '240 min'],
    [14401, '240 min 1 s'],
  ])('shows %i seconds without rounding', (seconds, expected) => {
    expect(showDuration(seconds)).toBe(expected)
  })

  it('turns the text of the form into an instant with the offset of that day, and back', () => {
    expect(instantOf('2026-12-16 11:00:01')).toBe('2026-12-16T11:00:01-03:00')
    expect(instantOf('2026-07-01 00:00:00')).toBe('2026-07-01T00:00:00-04:00')
    expect(wallText('2026-12-16T14:00:01Z')).toBe('2026-12-16 11:00:01')
    expect(instantOf(wallText('2026-12-16T00:00:00-03:00'))).toBe('2026-12-16T00:00:00-03:00')
  })

  it.each([
    '', '2026-12-16', '2026-12-16 11:00', '16-12-2026 11:00:00', '2026-02-30 10:00:00', '2026-12-16 24:00:00', '2026-12-16 10:60:00',
    // The clocks of the zone jump from 23:59:59 to 01:00:00 on this day.
    '2026-09-06 00:30:00',
  ])('refuses %j', (text) => {
    expect(instantOf(text)).toBeUndefined()
  })

  it('takes the first of the two times when an hour repeats', () => {
    expect(instantOf('2026-04-04 23:30:00')).toBe('2026-04-04T23:30:00-03:00')
  })

  it('counts the seconds between two instants', () => {
    expect(secondsBetween('2026-12-16T10:20:00-03:00', '2026-12-16T14:00:00Z')).toBe(2400)
    expect(secondsBetween('2026-12-16T11:00:00-03:00', '2026-12-16T10:59:59-03:00')).toBe(-1)
  })
})

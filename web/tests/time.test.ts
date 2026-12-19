import { describe, expect, it } from 'vitest'
import { after, instantOf, secondsBetween, showBriefly, showDuration, showInstant, showTime, wallText } from '../src/lib/time'

describe('the times of the shift', () => {
  it('writes a duration in a few letters without rounding it up', () => {
    expect([0, 59, 60, 3599, 3600, 4139, 15539].map(showBriefly)).toEqual(['0 s', '59 s', '1 min', '59 min', '1 h', '1 h 8', '4 h 18'])
  })

  it('shows an instant with the clock of the service zone, whatever offset it carries', () => {
    expect(showInstant('2026-12-16T11:00:01-03:00')).toBe('16-12-2026 11:00:01')
    expect(showInstant('2026-12-16T14:00:01Z')).toBe('16-12-2026 11:00:01')
    expect(showInstant('2026-07-01T04:00:00Z')).toBe('01-07-2026 00:00:00')
  })

  it.each([
    [0, '0 min'],
    [59, '59 s'],
    [60, '1 min'],
    [7500, '2 h 5 min'],
    [14400, '4 h'],
    [14401, '4 h 1 s'],
  ])('shows %i seconds without rounding', (seconds, expected) => {
    expect(showDuration(seconds)).toBe(expected)
  })

  it('drops from a time the date of the same day and the seconds that are zero, and nothing else', () => {
    const now = '2026-12-16T12:00:00-03:00'
    expect(showTime('2026-12-16T11:05:00-03:00', now)).toBe('11:05')
    expect(showTime('2026-12-16T11:05:01-03:00', now)).toBe('11:05:01')
    expect(showTime('2026-12-15T23:59:00-03:00', now)).toBe('15-12-2026 23:59:00')
    expect(showTime(after(now, 90), now)).toBe('12:01:30')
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

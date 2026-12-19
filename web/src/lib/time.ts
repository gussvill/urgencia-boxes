/** The service works with the clock of this zone, so the console shows it whatever the zone of the browser is. */
const clock = new Intl.DateTimeFormat('en-US', {
  timeZone: 'America/Santiago',
  hourCycle: 'h23',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  timeZoneName: 'longOffset',
})

const day = 24 * 60 * 60 * 1000

function partsOf(time: number) {
  const parts = Object.fromEntries(clock.formatToParts(time).map(({ type, value }) => [type, value]))
  return {
    date: [parts.year, parts.month, parts.day],
    time: `${parts.hour}:${parts.minute}:${parts.second}`,
    offset: (parts.timeZoneName ?? '').replace('GMT', '') || '+00:00',
  }
}

export function showInstant(instant: string): string {
  const { date, time } = partsOf(Date.parse(instant))
  return `${date.toReversed().join('-')} ${time}`
}

/** The time of an instant, with its date only when it is not the day of the reference and its seconds only when it has them. */
export function showTime(instant: string, reference: string): string {
  const { date, time } = partsOf(Date.parse(instant))
  return date.join() === partsOf(Date.parse(reference)).date.join() ? time.replace(/:00$/, '') : showInstant(instant)
}

/** The instant that comes some seconds after another one. */
export const after = (instant: string, seconds: number): string => new Date(Date.parse(instant) + seconds * 1000).toISOString()

/** Hours, minutes and seconds without rounding, because a single second can change the category. */
export function showDuration(seconds: number): string {
  const parts = [[Math.floor(seconds / 3600), 'h'], [Math.floor(seconds / 60) % 60, 'min'], [seconds % 60, 's']] as const
  return parts.filter(([amount]) => amount > 0).map(([amount, unit]) => `${amount} ${unit}`).join(' ') || '0 min'
}

/** A duration for a place where only a few letters fit. It never rounds up, and the whole one always goes with it. */
export function showBriefly(seconds: number): string {
  const [hours, minutes] = [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60]
  if (hours > 0) return minutes > 0 ? `${hours} h ${minutes}` : `${hours} h`
  return minutes > 0 ? `${minutes} min` : `${seconds} s`
}

/** The instant as the forms write it, such as 2026-12-16 11:00:01. */
export function wallText(instant: string): string {
  const { date, time } = partsOf(Date.parse(instant))
  return `${date.join('-')} ${time}`
}

/**
 * The instant that a form text names, with the offset of that day. It is undefined for a text that the clock of the
 * zone never shows. When an hour repeats, it is the first one.
 */
export function instantOf(text: string): string | undefined {
  if (!/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/.test(text)) return undefined
  const local = text.replace(' ', 'T')
  const near = Date.parse(`${local}Z`)
  if (Number.isNaN(near)) return undefined
  return [near - day, near + day]
    .map((time) => `${local}${partsOf(time).offset}`)
    .find((instant) => wallText(instant) === text)
}

export const secondsBetween = (from: string, to: string): number => (Date.parse(to) - Date.parse(from)) / 1000

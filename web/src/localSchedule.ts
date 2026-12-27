import { localTime } from './relay'

export function localInput(iso: string) {
  return localTime(iso, true).replace(' ', 'T')
}

export function utcOffset(date: Date) {
  const minutes = -date.getTimezoneOffset()
  const hours = String(Math.floor(Math.abs(minutes) / 60)).padStart(2, '0')
  const rest = String(Math.abs(minutes) % 60).padStart(2, '0')
  return 'UTC' + (minutes < 0 ? '-' : '+') + hours + ':' + rest
}

export function localScheduleChoices(value: string) {
  const normalized = value.length === 16 ? value + ':00' : value
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}$/.test(normalized)) return []
  const wallTime = Date.parse(normalized + 'Z')
  if (!Number.isFinite(wallTime)) return []

  // Try the offsets on both sides of a clock change, including non-hour shifts.
  // Only keep instants that round-trip to the input. Gaps yield none, overlaps yield two.
  const day = 86_400_000
  const offsets = new Set([wallTime - day, wallTime, wallTime + day].map(t => new Date(t).getTimezoneOffset()))
  return [...offsets].sort((a, b) => a - b).flatMap(minutes => {
    const instant = new Date(wallTime + minutes * 60_000)
    const iso = instant.toISOString()
    return localInput(iso) === normalized ? [{ iso, offset: utcOffset(instant) }] : []
  })
}

export function offsetSuffix(iso: string) {
  return localScheduleChoices(localInput(iso)).length > 1 ? ' ' + utcOffset(new Date(iso)) : ''
}

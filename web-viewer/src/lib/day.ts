import type { PerchEvent } from './api'

/** An event together with the camera it came from. Event ids are only unique within one camera. */
export interface DayEvent extends PerchEvent {
  key: string
  cameraId: string
  cameraName: string
  /** The event as its camera sent it: a new object only after that camera was asked again. */
  source: PerchEvent
}

export interface DayRange {
  /** Inclusive, epoch milliseconds. */
  from: number
  /** Exclusive, epoch milliseconds. */
  to: number
}

export interface Hour {
  events: number
  person: boolean
}

/** Moves by whole calendar days, so a day can last 23 or 25 hours. */
export function startOfDay(timestamp: number, offsetDays = 0): number {
  const date = new Date(timestamp)
  return new Date(date.getFullYear(), date.getMonth(), date.getDate() + offsetDays).getTime()
}

export function dayRange(timestamp: number): DayRange {
  return { from: startOfDay(timestamp), to: startOfDay(timestamp, 1) }
}

export const isPerson = (event: Pick<PerchEvent, 'type'>): boolean => event.type.startsWith('FACE_')

export function eventLabel(event: Pick<PerchEvent, 'type' | 'title'>): string {
  if (isPerson(event)) return 'Person'
  if (event.type === 'MOTION') return 'Motion'
  return event.title || 'Camera notice'
}

/** 24 clock hours. Problems with the camera itself (SYSTEM) are not activity and are left out. */
export function hoursOf(events: PerchEvent[], { from, to }: DayRange): Hour[] {
  const hours: Hour[] = Array.from({ length: 24 }, () => ({ events: 0, person: false }))
  for (const event of events) {
    if (event.type === 'SYSTEM' || event.timestamp < from || event.timestamp >= to) continue
    const hour = hours[new Date(event.timestamp).getHours()]
    hour.events++
    if (isPerson(event)) hour.person = true
  }
  return hours
}

export function hourName(hour: number): string {
  return new Date(2000, 0, 1, hour).toLocaleTimeString(undefined, { hour: 'numeric', minute: '2-digit' })
}

export function describeHours(hours: Hour[]): string {
  const total = hours.reduce((sum, hour) => sum + hour.events, 0)
  if (total === 0) return 'No activity.'
  const busiest = hours.reduce((best, hour, index) => (hour.events > hours[best].events ? index : best), 0)
  const people = hours.flatMap((hour, index) => (hour.person ? [hourName(index)] : []))
  return [
    `${total} ${total === 1 ? 'event' : 'events'}.`,
    `Busiest hour: ${hourName(busiest)}, with ${hours[busiest].events}.`,
    people.length > 0 ? `People seen in the hours from ${people.join(', ')}.` : 'No people seen.',
  ].join(' ')
}

/** Newest first. */
export function mergeEvents(sources: { cameraId: string; cameraName: string; events: PerchEvent[] }[]): DayEvent[] {
  return sources
    .flatMap(({ cameraId, cameraName, events }) =>
      events.map(event => ({ ...event, key: `${cameraId}:${event.id}`, cameraId, cameraName, source: event })),
    )
    .sort((a, b) => b.timestamp - a.timestamp || b.id - a.id)
}

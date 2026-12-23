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
  /** How many of them had a person. */
  people: number
}

/** Moves by whole calendar days, so a day can last 23 or 25 hours. */
export function startOfDay(timestamp: number, offsetDays = 0): number {
  const date = new Date(timestamp)
  return new Date(date.getFullYear(), date.getMonth(), date.getDate() + offsetDays).getTime()
}

export function dayRange(timestamp: number): DayRange {
  return { from: startOfDay(timestamp), to: startOfDay(timestamp, 1) }
}

/** What an event is about, in the words of the filter. */
export type EventKind = 'person' | 'motion' | 'pet' | 'vehicle' | 'message' | 'greeting' | 'system'

type Typed = Pick<PerchEvent, 'type'>

export function eventKind({ type }: Typed): EventKind {
  switch (type) {
    case 'PERSON':
    case 'FACE_STRANGER':
    case 'FACE_RECOGNIZED':
      return 'person'
    case 'PET':
      return 'pet'
    case 'VEHICLE':
      return 'vehicle'
    case 'MOTION':
      return 'motion'
    case 'MESSAGE':
      return 'message'
    case 'GREETING':
      return 'greeting'
    default:
      return 'system'
  }
}

/** What the camera itself did. Not something that happened in front of it. */
export const isQuiet = (event: Typed): boolean => ['greeting', 'system'].includes(eventKind(event))

export function eventLabel(event: Pick<PerchEvent, 'type' | 'title' | 'people'>): string {
  switch (eventKind(event)) {
    case 'person':
      return event.people > 1 ? `${event.people} people` : 'Person'
    case 'pet':
      return 'Pet'
    case 'vehicle':
      return 'Vehicle'
    case 'motion':
      return 'Motion'
    case 'message':
      return 'Message'
    case 'greeting':
      return 'Greeting'
    case 'system':
      return event.title || 'Camera notice'
  }
}

export type EventFilter = 'all' | 'person' | 'motion' | 'pet' | 'vehicle' | 'message'

const FILTERS: [EventFilter, string][] = [
  ['all', 'All'],
  ['person', 'People'],
  ['motion', 'Motion'],
  ['pet', 'Pets'],
  ['vehicle', 'Vehicles'],
  ['message', 'Messages'],
]

/** The filters that would show something, in a fixed order. Empty when there is nothing to choose. */
export function filtersFor(events: Typed[]): [EventFilter, string][] {
  const kinds = new Set<string>(events.map(eventKind))
  const found = FILTERS.filter(([id]) => id === 'all' || kinds.has(id))
  return found.length > 2 ? found : []
}

/** 24 clock hours. What the camera itself did is not activity and is left out. */
export function hoursOf(events: PerchEvent[], { from, to }: DayRange): Hour[] {
  const hours: Hour[] = Array.from({ length: 24 }, () => ({ events: 0, people: 0 }))
  for (const event of events) {
    if (isQuiet(event) || event.timestamp < from || event.timestamp >= to) continue
    const hour = hours[new Date(event.timestamp).getHours()]
    hour.events++
    if (eventKind(event) === 'person') hour.people++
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
  const people = hours.flatMap((hour, index) => (hour.people > 0 ? [hourName(index)] : []))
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

import { useEffect, useRef, useState } from 'react'
import { useSnapshot } from '../hooks/useMedia'
import { useSoundFile } from '../hooks/useSoundFile'
import type { PerchClient } from '../lib/api'
import { eventKind, eventLabel, isQuiet, type DayEvent } from '../lib/day'
import { formatClock, formatTime } from '../lib/format'
import { Icon } from './Icon'

interface EventListProps {
  guest: (id: string) => boolean
  events: DayEvent[]
  clientFor: (cameraId: string) => PerchClient | null
  onOpen: (key: string) => void
}

export function EventList({ guest, events, clientFor, onOpen }: EventListProps) {
  return (
    <ul className="events">
      {events.map(event => {
        if (isQuiet(event)) return <QuietRow key={event.key} event={event} />
        const Row = event.type === 'MESSAGE' && !guest(event.cameraId) ? MessageRow : EventRow
        return <Row key={event.key} event={event} client={clientFor(event.cameraId)} onOpen={onOpen} />
      })}
    </ul>
  )
}

/** Turns true once the row comes near the visible part of the page, and stays true. */
function useSeen<T extends HTMLElement>() {
  const ref = useRef<T>(null)
  const [seen, setSeen] = useState(typeof IntersectionObserver === 'undefined')
  useEffect(() => {
    if (seen || !ref.current) return
    const observer = new IntersectionObserver(
      entries => {
        if (entries.some(entry => entry.isIntersecting)) setSeen(true)
      },
      { rootMargin: '300px' },
    )
    observer.observe(ref.current)
    return () => observer.disconnect()
  }, [seen])
  return { ref, seen }
}

interface EventRowProps {
  event: DayEvent
  client: PerchClient | null
  onOpen: (key: string) => void
}

function Time({ event }: { event: DayEvent }) {
  return <time dateTime={new Date(event.timestamp).toISOString()}>{formatTime(event.timestamp)}</time>
}

function Photo({ event, client, seen }: { event: DayEvent; client: PerchClient | null; seen: boolean }) {
  const photo = useSnapshot(client, event.cameraId, seen && event.hasSnapshot ? event.id : null)
  return (
    <span className="photo">
      {photo ? <img src={photo} alt="" /> : !event.hasSnapshot && <Icon name={eventKind(event)} />}
      {event.clipSeconds !== null && event.clipState !== 'none' && event.clipState !== 'deleted' && (
        <span className="length">{formatClock(event.clipSeconds)}</span>
      )}
    </span>
  )
}

function Label({ event }: { event: DayEvent }) {
  return (
    <span className="event-text">
      <span className="event-label">
        <Icon name={eventKind(event)} size={20} />
        {eventLabel(event)}
      </span>
      <span className="muted">{event.cameraName}</span>
    </span>
  )
}

function EventRow({ event, client, onOpen }: EventRowProps) {
  const { ref, seen } = useSeen<HTMLLIElement>()
  return (
    <li ref={ref}>
      <button className={`event ${eventKind(event)}`} onClick={() => onOpen(event.key)}>
        <Photo event={event} client={client} seen={seen} />
        <Label event={event} />
        <Time event={event} />
      </button>
    </li>
  )
}

/** What the camera itself did: one line, nothing to open. */
function QuietRow({ event }: { event: DayEvent }) {
  const greeting = event.type === 'GREETING'
  return (
    <li className="quiet">
      <Icon name={eventKind(event)} size={20} />
      <span>
        {greeting ? `${event.cameraName} said: ${event.description || 'a stored message'}` : `${event.cameraName}: ${eventLabel(event)}`}
        {!greeting && event.description && <span className="more">{event.description}</span>}
      </span>
      <Time event={event} />
    </li>
  )
}

/** A visitor's words play here. The photo opens the clip of the visit. */
function MessageRow({ event, client, onOpen }: EventRowProps) {
  const { ref, seen } = useSeen<HTMLLIElement>()
  const { state, time, duration, toggle } = useSoundFile(signal =>
    client ? client.getVisitorAudio(event.id, signal) : Promise.reject(new Error('offline')),
  )
  const on = state === 'playing' || state === 'loading'
  return (
    <li ref={ref} className="event message">
      <button
        className="photo-button"
        aria-label={`Open the clip of the visitor message at ${formatTime(event.timestamp)}`}
        onClick={() => onOpen(event.key)}
      >
        <Photo event={event} client={client} seen={seen} />
      </button>
      <span className="event-text">
        <Label event={event} />
        <span className="audio">
          <button className="round play" aria-label={on ? 'Pause message' : 'Play message'} onClick={toggle}>
            <Icon name={on ? 'pause' : 'play'} size={20} />
          </button>
          {state === 'failed' ? (
            <span role="alert" className="error">
              It can't be played. Try again.
            </span>
          ) : (
            <>
              <span className="track">
                <span style={{ width: duration > 0 ? `${Math.min(100, (time / duration) * 100)}%` : 0 }} />
              </span>
              <span className="clock muted">{state === 'loading' ? 'Loading' : formatClock(on || time > 0 ? time : duration)}</span>
            </>
          )}
        </span>
      </span>
      <Time event={event} />
    </li>
  )
}

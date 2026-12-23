import { useEffect, useRef, useState } from 'react'
import { useSnapshot } from '../hooks/useMedia'
import type { PerchClient } from '../lib/api'
import { eventLabel, type DayEvent } from '../lib/day'
import { formatTime } from '../lib/format'

interface EventListProps {
  events: DayEvent[]
  clientFor: (cameraId: string) => PerchClient | null
  onOpen: (key: string) => void
}

export function EventList({ events, clientFor, onOpen }: EventListProps) {
  return (
    <ul className="events">
      {events.map(event => (
        <EventRow key={event.key} event={event} client={clientFor(event.cameraId)} onOpen={onOpen} />
      ))}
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

function EventRow({ event, client, onOpen }: EventRowProps) {
  const { ref, seen } = useSeen<HTMLLIElement>()
  const photo = useSnapshot(client, event.cameraId, seen && event.hasSnapshot ? event.id : null)
  return (
    <li ref={ref}>
      <button className="event" onClick={() => onOpen(event.key)}>
        <time dateTime={new Date(event.timestamp).toISOString()}>{formatTime(event.timestamp)}</time>
        <span className={event.hasSnapshot ? 'photo' : 'photo none'}>{photo && <img src={photo} alt="" />}</span>
        <span className="event-text">
          <span className="event-label">{eventLabel(event)}</span>
          <span className="muted">{event.cameraName}</span>
        </span>
      </button>
    </li>
  )
}

import { useMemo, useState } from 'react'
import { useSnapshot } from '../hooks/useMedia'
import type { PerchClient } from '../lib/api'
import { eventKind, eventLabel, type DayEvent } from '../lib/day'
import { formatTime } from '../lib/format'
import { Icon } from './Icon'
import { IconButton } from './IconButton'

interface Props {
  events: DayEvent[]
  clientFor: (id: string) => PerchClient | null
  onOpen: (key: string) => void
}

function summary(events: DayEvent[]) {
  const clips = new Set<string>()
  const cameras = new Set<string>()
  const counts = new Map<string, number>()
  for (const event of events) {
    cameras.add(event.cameraId)
    if (event.clipState === 'ready' && event.clipId !== null) clips.add(event.cameraId + ':' + event.clipId)
    const kind = eventKind(event)
    counts.set(kind, (counts.get(kind) ?? 0) + 1)
  }
  const kinds = Array.from(counts, ([kind, n]) => kind + ' × ' + n)
  return [cameras.size + (cameras.size === 1 ? ' camera' : ' cameras'),
    clips.size + (clips.size === 1 ? ' local clip' : ' local clips'), ...kinds].join(' · ')
}

function Frame({ event, client }: { event: DayEvent; client: PerchClient | null }) {
  const url = useSnapshot(client, event.cameraId, event.hasSnapshot ? event.id : null)
  return (
    <>
      <span className="photo">{url ? <img src={url} alt="" /> : <Icon name={eventKind(event)} />}</span>
      <time>{formatTime(event.timestamp)}</time>
    </>
  )
}

/** Step through actual detections, including separate events in the same second. */
export function Timeline({ events, clientFor, onOpen }: Props) {
  const [key, setKey] = useState<string | null>(null)
  const ordered = useMemo(() => [...events].reverse(), [events])
  const details = useMemo(() => summary(events), [events])
  const last = events.length - 1
  const found = ordered.findIndex(event => event.key === key)
  const index = found < 0 ? last : found
  const current = ordered[index]
  const start = Math.max(0, Math.min(index - 2, last - 4))
  const select = (i: number) => setKey(ordered[i].key)
  const label = [formatTime(current.timestamp, true), current.cameraName, eventLabel(current)].join(' · ')
  return (
    <section className="timeline" aria-label="Event timeline">
      <h3>Event timeline</h3>
      <p className="muted">{details}</p>
      {last > 0 && <p className="muted">First {formatTime(ordered[0].timestamp)} · Latest {formatTime(ordered[last].timestamp)}</p>}
      <div className="film">
        {ordered.slice(start, start + 5).map(event => (
          <button key={event.key} aria-label={`Preview ${event.cameraName} at ${formatTime(event.timestamp, true)}`}
            title={event.cameraName + ' · ' + eventLabel(event)} aria-pressed={current.key === event.key}
            onClick={() => setKey(event.key)}>
            <Frame event={event} client={clientFor(event.cameraId)} />
          </button>
        ))}
      </div>
      {last > 0 && (
        <div className="scrub">
          <IconButton className="plain" icon="back" label="Earlier preview" disabled={!index} onClick={() => select(index - 1)} />
          <input type="range" aria-label="Browse events" min={0} max={last} value={index}
            aria-valuetext={`${index + 1} of ${last + 1}, ${label}`} onChange={e => select(Number(e.target.value))} />
          <IconButton className="plain" icon="next" label="Later preview" disabled={index === last} onClick={() => select(index + 1)} />
        </div>
      )}
      <button className="review" aria-label="Open selected event" onClick={() => onOpen(current.key)}>
        <span>{label}</span><Icon name="next" size={20} />
      </button>
    </section>
  )
}

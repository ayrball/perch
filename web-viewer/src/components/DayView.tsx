import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { accessOf, canReadEvents, type LinkedCamera } from '../hooks/useCameraLinks'
import { eventPairing, useDayEvents, type News } from '../hooks/useDayEvents'
import { dayRange, eventKind, filtersFor, hoursOf, isQuiet, startOfDay, type EventFilter } from '../lib/day'
import { ClipView } from './ClipView'
import { Timeline } from './Timeline'
import { EventList } from './EventList'
import { HourChart } from './HourChart'
import { IconButton } from './IconButton'
import { LiveVideo } from './LiveVideo'
import { nowText } from './Wall'

const CLOCK_MS = 10_000

/** Which day is shown, and the event that is open in it. */
export interface DayPlace {
  /** Null follows today, also past midnight. */
  pastDay: number | null
  openKey: string | null
}

export const TODAY: DayPlace = { pastDay: null, openKey: null }

interface DayViewProps {
  links: LinkedCamera[]
  selectedId: string
  onSelect: (cameraId: string) => void
  onOpenLive: (cameraId: string) => void
  place: DayPlace
  onPlace: (place: DayPlace) => void
  news: News
  bar: ReactNode
  /** The live view was just closed, so the keyboard goes back to the button that opened it. */
  fromLive: boolean
}

function useToday(): number {
  const [today, setToday] = useState(() => startOfDay(Date.now()))
  useEffect(() => {
    const timer = setInterval(() => setToday(startOfDay(Date.now())), CLOCK_MS)
    return () => clearInterval(timer)
  }, [])
  return today
}

function dayTitle(day: number, today: number): string {
  if (day === today) return 'Today'
  if (day === startOfDay(today, -1)) return 'Yesterday'
  return new Date(day).toLocaleDateString(undefined, { weekday: 'long' })
}

export function DayView({ links, selectedId, onSelect, onOpenLive, place, onPlace, news, bar, fromLive }: DayViewProps) {
  const today = useToday()
  const { pastDay, openKey } = place
  const [wanted, setWanted] = useState<EventFilter>('all')
  const expand = useRef<HTMLButtonElement>(null)
  const day = pastDay ?? today
  const isToday = day === today
  const range = useMemo(() => dayRange(day), [day])

  const readable = links.filter(canReadEvents)
  const guest = (id: string) => readable.some(link => link.camera.id === id && accessOf(link) === 'clips')
  const { events, loading, missing } = useDayEvents(readable, range, isToday, news)
  const clientFor = (cameraId: string) => readable.find(({ camera }) => camera.id === cameraId)?.client ?? null
  const selected = links.find(({ camera }) => camera.id === selectedId) ?? links[0]

  const filters = useMemo(() => filtersFor(events), [events])
  // A filter that has nothing to show any more, for example on another day, does not hide the others.
  const filter = filters.some(([id]) => id === wanted) ? wanted : 'all'
  const shown = useMemo(() => (filter === 'all' ? events : events.filter(event => eventKind(event) === filter)), [events, filter])
  const playable = useMemo(() => shown.filter(event => !isQuiet(event)), [shown])

  // An event that an alert asked for can still be on its way. Once it was here it stays open.
  const arrived = useRef<{ key: string; pairing: string } | null>(null)
  const link = readable.find(link => openKey?.startsWith(link.camera.id + ':'))
  const pairing = link && eventPairing(link)
  if (arrived.current?.key !== openKey) arrived.current = null
  if (openKey && pairing && !arrived.current && events.some(event => event.key === openKey)) {
    arrived.current = { key: openKey, pairing }
  }
  const changedPairing = arrived.current !== null && arrived.current.pairing !== pairing
  const clipOpen = openKey !== null && arrived.current !== null && !changedPairing

  useEffect(() => {
    if (changedPairing) onPlace({ pastDay, openKey: null })
  }, [changedPairing, onPlace, pastDay])

  useEffect(() => {
    if (fromLive) expand.current?.focus()
  }, [fromLive])

  const move = (days: number) => {
    const next = startOfDay(day, days)
    if (next <= today) onPlace({ pastDay: next === today ? null : next, openKey: null })
  }
  const open = (key: string | null) => onPlace({ pastDay, openKey: key })
  const now = nowText(selected)

  return (
    <>
      <main className="day" inert={clipOpen}>
        {bar}

        <section className="now" aria-label="Live">
          <div className="picture">
            <LiveVideo key={selected.camera.id} link={selected} fit="contain" />
            <p className="tile-label">
              <span className={selected.status ? 'dot on' : 'dot'} />
              <span className="tile-name">{selected.camera.name}</span>
              {now && <span className="tile-now">{now}</span>}
            </p>
            <IconButton
              ref={expand}
              icon="expand"
              label={`Open live view of ${selected.camera.name}`}
              className="expand"
              onClick={() => onOpenLive(selected.camera.id)}
            />
          </div>
          {links.length > 1 && (
            <div role="group" aria-label="Camera" className="chips">
              {links.map(({ camera }) => (
                <button key={camera.id} aria-pressed={camera.id === selected.camera.id} onClick={() => onSelect(camera.id)}>
                  {camera.name}
                </button>
              ))}
            </div>
          )}
        </section>

        <section className="the-day" aria-label="Events">
          {readable.length === 0 ? (
            <p className="notice">Live view only. This code does not include events.</p>
          ) : (
            <>
              <div className="day-nav">
                <div aria-live="polite">
                  <h2>{dayTitle(day, today)}</h2>
                  <p className="muted">
                    {new Date(day).toLocaleDateString(undefined, { day: 'numeric', month: 'long', year: 'numeric' })}
                  </p>
                </div>
                <div className="button-row">
                  <IconButton icon="back" label="Previous day" className="outline" onClick={() => move(-1)} />
                  <IconButton icon="next" label="Next day" className="outline" aria-disabled={isToday} onClick={() => move(1)} />
                </div>
              </div>

              <HourChart hours={hoursOf(shown, range)} />

              {filters.length > 0 && (
                <div role="group" aria-label="Show" className="chips small">
                  {filters.map(([id, label]) => (
                    <button key={id} aria-pressed={id === filter} onClick={() => setWanted(id)}>
                      {label}
                    </button>
                  ))}
                </div>
              )}

              {playable.length > 0 && (
                <Timeline key={day + filter} events={playable} clientFor={clientFor} onOpen={open} />
              )}

              {missing.length > 0 && (
                <p role="status" className="notice">
                  {missing.join(', ')} can't be reached. Some events may be missing.
                </p>
              )}
              {shown.length > 0 ? (
                <EventList guest={guest} events={shown} clientFor={clientFor} onOpen={open} />
              ) : (
                (loading || missing.length === 0) && <p className="muted empty">{loading ? 'Loading' : 'Nothing happened this day.'}</p>
              )}
            </>
          )}
        </section>
      </main>
      {clipOpen && (
        <ClipView
          events={playable.some(event => event.key === openKey) ? playable : events.filter(event => !isQuiet(event))}
          guest={guest}
          allEvents={events}
          openKey={openKey}
          clientFor={clientFor}
          onOpen={open}
          onClose={() => open(null)}
        />
      )}
    </>
  )
}

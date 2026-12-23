import { useEffect, useMemo, useState, type ReactNode } from 'react'
import type { LinkedCamera } from '../hooks/useCameraLinks'
import { useDayEvents } from '../hooks/useDayEvents'
import { dayRange, hoursOf, startOfDay } from '../lib/day'
import { ClipView } from './ClipView'
import { EventList } from './EventList'
import { HourChart } from './HourChart'
import { LiveVideo } from './LiveVideo'

const CLOCK_MS = 10_000

interface DayViewProps {
  links: LinkedCamera[]
  selectedId: string
  onSelect: (cameraId: string) => void
  bar: ReactNode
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

function nowText({ connection, status }: LinkedCamera): string {
  if (connection === 'connecting') return 'Connecting'
  if (!status) return 'Not reachable'
  if (status.faceCount > 0) return 'Person now'
  return status.motion ? 'Motion now' : 'No movement now'
}

export function DayView({ links, selectedId, onSelect, bar }: DayViewProps) {
  const today = useToday()
  // Null follows today, also past midnight.
  const [pastDay, setPastDay] = useState<number | null>(null)
  const [openKey, setOpenKey] = useState<string | null>(null)
  const day = pastDay ?? today
  const isToday = day === today
  const range = useMemo(() => dayRange(day), [day])

  const { events, loading, missing } = useDayEvents(links, range, isToday)
  const clientFor = (cameraId: string) => links.find(({ camera }) => camera.id === cameraId)?.client ?? null
  const selected = links.find(({ camera }) => camera.id === selectedId) ?? links[0]

  const move = (days: number) => {
    const next = startOfDay(day, days)
    if (next <= today) setPastDay(next === today ? null : next)
  }

  return (
    <>
      <main className="day" inert={openKey !== null}>
        <header className="day-header">
          <h1>Perch</h1>
          {bar}
        </header>

        <section className="now" aria-label="Live">
          <div className="picture">
            <LiveVideo key={selected.camera.id} link={selected} fit="contain" />
          </div>
          <div className="now-line">
            {links.length > 1 ? (
              <div role="group" aria-label="Camera" className="switch">
                {links.map(({ camera }) => (
                  <button key={camera.id} aria-pressed={camera.id === selected.camera.id} onClick={() => onSelect(camera.id)}>
                    {camera.name}
                  </button>
                ))}
              </div>
            ) : (
              <h2>{selected.camera.name}</h2>
            )}
            <p className="muted">{nowText(selected)}</p>
          </div>
        </section>

        <section className="the-day" aria-label="Events">
          <div className="day-nav">
            <div aria-live="polite">
              <h2>{dayTitle(day, today)}</h2>
              <p className="muted">
                {new Date(day).toLocaleDateString(undefined, { day: 'numeric', month: 'long', year: 'numeric' })}
              </p>
            </div>
            <div className="button-row">
              <button className="button" aria-label="Previous day" onClick={() => move(-1)}>
                Previous
              </button>
              <button className="button" aria-label="Next day" aria-disabled={isToday} onClick={() => move(1)}>
                Next
              </button>
            </div>
          </div>

          <HourChart hours={hoursOf(events, range)} />

          {missing.length > 0 && (
            <p role="status" className="notice">
              {missing.join(', ')} can't be reached. Some events may be missing.
            </p>
          )}
          {events.length > 0 ? (
            <EventList events={events} clientFor={clientFor} onOpen={setOpenKey} />
          ) : (
            (loading || missing.length === 0) && <p className="muted empty">{loading ? 'Loading' : 'Nothing happened this day.'}</p>
          )}
        </section>
      </main>
      {openKey !== null && (
        <ClipView
          events={events}
          openKey={openKey}
          clientFor={clientFor}
          onOpen={setOpenKey}
          onClose={() => setOpenKey(null)}
        />
      )}
    </>
  )
}

import { useEffect, useLayoutEffect, useRef, useState, type RefObject } from 'react'
import { HttpError, UnauthorizedError, type PerchClient, type RecordingEntry, type RecordingPage } from '../lib/api'
import type { Camera } from '../lib/cameras'
import type { DayEvent } from '../lib/day'
import { formatBytes, formatClock } from '../lib/format'
import { ClipView } from './ClipView'
import { Icon } from './Icon'
import { IconButton } from './IconButton'

interface RecordingsProps {
  camera: Camera
  client: PerchClient
  onBack: () => void
  onClose: () => void
}

// Mount only in the visible panel. ClipView supplies its own keyboard handling during playback.
export function DialogKeys({ panel, onEscape }: { panel: RefObject<HTMLDivElement | null>; onEscape: () => void }) {
  useLayoutEffect(() => {
    const handleKey = (event: KeyboardEvent) => {
      const root = panel.current
      if (!root || event.defaultPrevented) return
      if (event.key === 'Escape') {
        if (event.target === document.body || (event.target instanceof Node && root.contains(event.target))) onEscape()
        return
      }
      if (event.key !== 'Tab') return
      const controls = root.querySelectorAll<HTMLElement>(
        'button:enabled, a[href], input:enabled:not([type="hidden"]), select:enabled, textarea:enabled',
      )
      const first = controls[0]
      const last = controls[controls.length - 1]
      const active = document.activeElement
      if (!root.contains(active) || (event.shiftKey ? active === root || active === first : active === last)) {
        event.preventDefault()
        const target = event.shiftKey ? last : first
        target?.focus()
      }
    }
    document.addEventListener('keydown', handleKey)
    return () => document.removeEventListener('keydown', handleKey)
  }, [panel, onEscape])
  return null
}

interface Request {
  before: number | null
  newer: number[]
}

function asEvent(camera: Camera, { recovered, privateLocal: _, ...clip }: RecordingEntry): DayEvent {
  const source = {
    ...clip,
    id: clip.clipId,
    type: 'SYSTEM' as const,
    title: recovered ? 'Recovered recording' : 'Recording',
    timestamp: clip.clipStart,
    description: '',
    people: 0,
    ongoing: false,
    hasSnapshot: false,
  }
  return { ...source, source, cameraId: camera.id, cameraName: camera.name, key: `${camera.id}:${clip.clipId}` }
}

function loadError(error: unknown) {
  if (error instanceof HttpError && error.status === 429) {
    return 'Too many attempts. Wait a minute and try again.'
  }
  if (error instanceof HttpError && (error.status === 404 || error.status === 405)) {
    return 'Update the Perch app on the camera phone to view recordings.'
  }
  if (error instanceof UnauthorizedError || (error instanceof HttpError && error.status === 403)) {
    return 'Only the camera owner can view recordings.'
  }
  return 'Could not load recordings. Check the camera connection and try again.'
}

export function Recordings({ camera, client, onBack, onClose }: RecordingsProps) {
  const panel = useRef<HTMLDivElement>(null)
  const [request, setRequest] = useState<Request>({ before: null, newer: [] })
  const [answer, setAnswer] = useState<{ request: Request; page?: RecordingPage; error?: string } | null>(null)
  const page = answer?.request === request ? answer.page : undefined
  const error = answer?.request === request ? answer.error : undefined
  const [openKey, setOpenKey] = useState<string | null>(null)
  const [lastClip, setLastClip] = useState<string | null>(null)
  const returnButton = useRef<HTMLButtonElement>(null)
  const back = useRef<HTMLButtonElement>(null)

  useEffect(() => {
    const controller = new AbortController()
    const { signal } = controller
    client.getRecordings(request.before, signal).then(
      result => {
        if (!signal.aborted) setAnswer({ request, page: result })
      },
      reason => {
        if (!signal.aborted) setAnswer({ request, error: loadError(reason) })
      },
    )
    return () => controller.abort()
  }, [client, request])

  useLayoutEffect(() => {
    if (openKey === null) (returnButton.current ?? back.current)?.focus()
  }, [openKey])

  const load = (next: Request) => {
    setRequest(next)
    panel.current?.focus()
  }
  const { newer } = request
  const older = () => {
    if (page?.nextBefore == null) return
    // The API excludes the cursor. Pin the first page to its original newest clip until Refresh.
    const bound = request.before ?? page.items[0].clipId + 1
    load({ before: page.nextBefore, newer: [...newer, bound] })
  }

  const items = page?.items ?? []
  const events = items.map(item => asEvent(camera, item))
  if (openKey !== null) {
    return (
      <ClipView
        library={true}
        events={events}
        allEvents={[]}
        guest={() => false}
        openKey={openKey}
        clientFor={id => id === camera.id ? client : null}
        onOpen={setOpenKey}
        onClose={() => {
          setLastClip(openKey)
          setOpenKey(null)
        }}
      />
    )
  }

  return (
    <>
      <DialogKeys panel={panel} onEscape={onBack} />
      <div ref={panel} tabIndex={-1} role="dialog" aria-modal="true" aria-labelledby="recordings-title" className="settings">
        <header className="settings-header">
          <IconButton ref={back} icon="back" label="Back to settings" className="plain" onClick={onBack} />
          <h1 id="recordings-title">Recordings</h1>
          <IconButton icon="close" label="Close" className="plain" onClick={onClose} />
        </header>
        <section aria-labelledby="recordings-camera">
          <h2 id="recordings-camera">{camera.name}</h2>
          <div className="button-row">
            <button
              className="button"
              disabled={!newer.length}
              onClick={() => load({ before: newer[newer.length - 1], newer: newer.slice(0, -1) })}
            >
              Newer
            </button>
            <button className="button" disabled={page?.nextBefore == null} onClick={older}>Older</button>
            <button className="button" onClick={() => load({ before: null, newer: [] })}>Refresh</button>
          </div>
          {error ? (
            <>
              <p role="alert" className="error">{error}</p>
              <button className="button" onClick={() => load({ ...request })}>Try again</button>
            </>
          ) : !page ? (
            <p role="status">Loading recordings…</p>
          ) : !items.length ? (
            <p role="status">No recordings found.</p>
          ) : (
            <ul>
              {items.map((item, index) => {
                const { key } = events[index]
                const location = item.clipState === 'drive_only' ? 'Drive only' : item.clipBackedUp ? 'Camera and Drive' : 'On camera'
                return (
                  <li key={key}>
                    <button
                      className="recording-entry"
                      ref={key === lastClip ? returnButton : undefined}
                      onClick={() => setOpenKey(key)}
                    >
                      <Icon name={item.clipState === 'drive_only' ? 'next' : 'play'} size={20} />
                      <span>
                        <span className="visually-hidden">Open recording </span>
                        <time>{new Date(item.clipStart).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'medium' })}</time>
                        <span className="muted">
                          {formatClock(item.clipSeconds)} · {formatBytes(item.clipBytes)} · {location}
                          {item.recovered && ' · Recovered'}
                        </span>
                        {item.privateLocal && (
                          <>
                            <br />
                            <span>Owner only · No automatic Drive backup</span>
                            <br />
                            <span className="muted">Perch could not confirm why this clip was saved. Playback may be incomplete.</span>
                          </>
                        )}
                      </span>
                    </button>
                  </li>
                )
              })}
            </ul>
          )}
        </section>
      </div>
    </>
  )
}

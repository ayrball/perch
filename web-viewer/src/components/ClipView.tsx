import { useCallback, useEffect, useRef, useState } from 'react'
import { useDialog } from '../hooks/useDialog'
import { useClip, useSnapshot, type ClipLoad } from '../hooks/useMedia'
import type { PerchClient, PerchEvent } from '../lib/api'
import { eventLabel, type DayEvent } from '../lib/day'
import { clipFilename, formatBytes, formatClock } from '../lib/format'

export const RECORDING_POLL_MS = 4000
/** Playback starts a little before the event, so you see what led to it. */
const LEAD_SECONDS = 3
/** The browser holds a whole clip in memory, and a much larger one can crash the tab. */
export const MAX_CLIP_BYTES = 300 * 1024 * 1024

const tooLarge = (event: PerchEvent) => (event.clipBytes ?? 0) > MAX_CLIP_BYTES

interface ClipViewProps {
  /** Newest first. */
  events: DayEvent[]
  openKey: string
  clientFor: (cameraId: string) => PerchClient | null
  onOpen: (key: string) => void
  onClose: () => void
}

/** The open event in its newest version, from the list or from a question about just this event. */
function useEvent(events: DayEvent[], openKey: string, clientFor: ClipViewProps['clientFor']) {
  const listed = events.find(event => event.key === openKey)
  const held = useRef(listed)
  // Keep showing the event when the list moves on, for example at midnight.
  if (listed) held.current = listed
  const base = held.current
  const [answer, setAnswer] = useState<{ cameraId: string; source: PerchEvent; event: PerchEvent } | null>(null)
  // The list is newer than the answer once this camera's events were loaded again.
  const source = base?.source
  const cameraId = base?.cameraId ?? ''
  const current =
    answer?.source === source ||
    // A list that left the camera earlier can arrive later. A finished clip never goes back to recording.
    (answer?.event.id === base?.id &&
      answer?.cameraId === base?.cameraId &&
      answer?.event.clipState === 'ready' &&
      base?.clipState === 'recording')
  const event = base && answer && current ? { ...base, ...answer.event } : base
  const client = event ? clientFor(event.cameraId) : null

  const refresh = useCallback(
    async (signal?: AbortSignal) => {
      if (!client || !source) return
      try {
        const next = await client.getEvent(source.id, source.timestamp, signal)
        if (next && !signal?.aborted) setAnswer({ cameraId, source, event: next })
      } catch {
        // Asked again later, or by the user.
      }
    },
    [client, cameraId, source],
  )

  const recording = event?.clipState === 'recording'
  useEffect(() => {
    if (!recording) return
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout>
    const ask = () => {
      timer = setTimeout(async () => {
        await refresh(controller.signal)
        if (!controller.signal.aborted) ask()
      }, RECORDING_POLL_MS)
    }
    ask()
    return () => {
      controller.abort()
      clearTimeout(timer)
    }
  }, [recording, refresh])

  return { event, client, refresh }
}

export function ClipView({ events, openKey, clientFor, onOpen, onClose }: ClipViewProps) {
  const dialog = useDialog<HTMLDivElement>(onClose)
  const { event, client, refresh } = useEvent(events, openKey, clientFor)
  const clipId = event?.clipState === 'ready' && !tooLarge(event) ? event.clipId : null
  const { load, retry } = useClip(client, event?.cameraId ?? '', clipId, () => void refresh())

  if (!event) return null
  const index = events.findIndex(item => item.key === openKey)
  const older = index >= 0 ? events[index + 1] : undefined
  const newer = index > 0 ? events[index - 1] : undefined
  const title = `${eventLabel(event)}, ${event.cameraName}`

  return (
    <div {...dialog} role="dialog" aria-modal="true" aria-labelledby="clip-title" className="clip">
      <header className="clip-header">
        <div aria-live="polite">
          <h2 id="clip-title">{title}</h2>
          <p className="muted">
            {new Date(event.timestamp).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'medium' })}
          </p>
        </div>
        <button className="button" onClick={onClose}>
          Close
        </button>
      </header>

      {load.state === 'ready' ? (
        // Several events can share one clip: each starts at its own place, without a new download.
        <Player key={`${event.key} ${load.url}`} url={load.url} event={event} />
      ) : (
        <Placeholder event={event} client={client} load={load} onRetry={retry} />
      )}

      <footer className="clip-footer">
        <div className="button-row">
          <button
            className="button"
            aria-label="Previous event"
            aria-disabled={!older}
            onClick={() => older && onOpen(older.key)}
          >
            Previous
          </button>
          <button className="button" aria-label="Next event" aria-disabled={!newer} onClick={() => newer && onOpen(newer.key)}>
            Next
          </button>
        </div>
        <div className="button-row">
          {event.clipBackedUp && event.clipState !== 'deleted' && <p className="muted">Saved to Drive</p>}
          {load.state === 'ready' && (
            <a className="button" href={load.url} download={clipFilename(event.cameraName, event.timestamp)}>
              Download
            </a>
          )}
        </div>
      </footer>
    </div>
  )
}

function Player({ url, event }: { url: string; event: DayEvent }) {
  const videoRef = useRef<HTMLVideoElement>(null)
  const [playing, setPlaying] = useState(false)
  const [time, setTime] = useState(0)
  const [duration, setDuration] = useState(event.clipSeconds ?? 0)
  const [broken, setBroken] = useState(false)

  const play = () => void videoRef.current?.play().catch(() => setPlaying(false))

  const begin = () => {
    const video = videoRef.current
    if (!video) return
    const length = Number.isFinite(video.duration) ? video.duration : (event.clipSeconds ?? 0)
    setDuration(length)
    const eventAt = event.clipStart === null ? 0 : (event.timestamp - event.clipStart) / 1000
    const start = Math.min(Math.max(0, eventAt - LEAD_SECONDS), Math.max(0, length - 1))
    video.currentTime = start
    setTime(start)
    play()
  }

  const seek = (seconds: number) => {
    if (videoRef.current) videoRef.current.currentTime = seconds
    setTime(seconds)
  }

  const syncTime = () => {
    if (videoRef.current) setTime(videoRef.current.currentTime)
  }

  if (broken) {
    return (
      <div className="clip-stage">
        <p role="alert">This browser can't play the clip. You can still download it.</p>
      </div>
    )
  }

  return (
    <>
      <div className="clip-stage">
        <video
          ref={videoRef}
          src={url}
          playsInline
          aria-label="Clip"
          onLoadedMetadata={begin}
          onTimeUpdate={syncTime}
          onPlay={() => setPlaying(true)}
          onPause={() => setPlaying(false)}
          onError={() => setBroken(true)}
        />
      </div>
      <div className="player">
        <button className="button" onClick={() => (playing ? videoRef.current?.pause() : play())}>
          {playing ? 'Pause' : 'Play'}
        </button>
        <input
          type="range"
          min={0}
          max={duration}
          step={0.1}
          value={Math.min(time, duration)}
          onChange={change => seek(Number(change.target.value))}
          aria-label="Position"
          aria-valuetext={`${formatClock(time)} of ${formatClock(duration)}`}
        />
        <span className="clock">
          {formatClock(time)} / {formatClock(duration)}
        </span>
      </div>
    </>
  )
}

interface PlaceholderProps {
  event: DayEvent
  client: PerchClient | null
  load: ClipLoad
  onRetry: () => void
}

/** What to show while there is no clip to play: the photo of the event and one plain sentence. */
function Placeholder({ event, client, load, onRetry }: PlaceholderProps) {
  const photo = useSnapshot(client, event.cameraId, event.hasSnapshot ? event.id : null)
  return (
    <div className="clip-stage">
      {photo && <img src={photo} alt="Photo of the event" />}
      <div className="clip-note">
        <ClipNote event={event} online={client !== null} load={load} onRetry={onRetry} />
      </div>
    </div>
  )
}

function ClipNote({ event, online, load, onRetry }: { event: DayEvent; online: boolean; load: ClipLoad; onRetry: () => void }) {
  switch (event.clipState) {
    case 'recording':
      return <p role="status">This clip is still being recorded. It opens here when it is finished.</p>
    case 'drive_only':
      return event.driveFileId ? (
        <>
          <p>This clip is only in Google Drive now.</p>
          <a
            className="button"
            href={`https://drive.google.com/file/d/${encodeURIComponent(event.driveFileId)}/view`}
            target="_blank"
            rel="noreferrer"
          >
            Open in Google Drive
          </a>
        </>
      ) : (
        <p>This clip is only in Google Drive now.</p>
      )
    case 'deleted':
      return <p>This clip was deleted from the phone and from Google Drive.</p>
    case 'none':
      return <p>{event.type === 'SYSTEM' && event.description ? event.description : 'There is no clip of this event.'}</p>
    case 'ready':
      if (tooLarge(event)) {
        return <p>This clip is {formatBytes(event.clipBytes ?? 0)}, too large to play in a browser. Watch it in the Perch app on a phone.</p>
      }
      if (load.state === 'failed') {
        return (
          <>
            <p role="alert">{load.message}</p>
            <button className="button" onClick={onRetry}>
              Try again
            </button>
          </>
        )
      }
      if (!online) return <p role="status">{event.cameraName} can't be reached. The clip opens when it is back.</p>
      return <Progress event={event} load={load} />
  }
}

function Progress({ event, load }: { event: DayEvent; load: ClipLoad }) {
  const received = load.state === 'loading' ? load.received : 0
  const total = (load.state === 'loading' ? load.total : null) ?? event.clipBytes
  if (!total) return <p>Loading the clip, {formatBytes(received)}</p>
  const percent = Math.min(100, Math.floor((received / total) * 100))
  return (
    <>
      <p>
        Loading the clip, {percent}% of {formatBytes(total)}
      </p>
      <progress max={100} value={percent} aria-label="Loading the clip" />
    </>
  )
}

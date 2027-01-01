import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react'
import { useDialog } from '../hooks/useDialog'
import { useClip, useSnapshot, type ClipLoad } from '../hooks/useMedia'
import { MAX_CLIP_BYTES, type PerchClient, type PerchEvent } from '../lib/api'
import { eventLabel, type DayEvent } from '../lib/day'
import { clipFilename, formatBytes, formatClock } from '../lib/format'
import { DisplayControls } from './DisplayControls'
import { SyncTrack, tracksFor } from './SyncTrack'
import { Icon } from './Icon'
import { IconButton } from './IconButton'

export { MAX_CLIP_BYTES }
export const RECORDING_POLL_MS = 4000
/** Playback starts a little before the event, so you see what led to it. */
const LEAD_SECONDS = 3

const tooLarge = (event: PerchEvent) => (event.clipBytes ?? 0) > MAX_CLIP_BYTES

interface ClipViewProps {
  /** Recording IDs have no corresponding alert to refresh or photograph. */
  library?: boolean
  /** Newest first. */
  events: DayEvent[]
  allEvents: DayEvent[]
  guest: (id: string) => boolean
  openKey: string
  clientFor: (cameraId: string) => PerchClient | null
  onOpen: (key: string) => void
  onClose: () => void
}

/** The open event in its newest version, from the list or from a question about just this event. */
function useEvent(events: DayEvent[], openKey: string, clientFor: ClipViewProps['clientFor'], library: boolean) {
  const listed = events.find(event => event.key === openKey)
  const held = useRef<DayEvent | undefined>(undefined)
  // Keep showing the event when the list moves on, for example at midnight.
  if (library) held.current = undefined
  else if (listed) held.current = listed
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
  const alertEvent = base && answer && current ? { ...base, ...answer.event } : base
  const event = library ? listed : alertEvent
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

  const recording = alertEvent?.clipState === 'recording'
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

export function ClipView({ library = false, events, allEvents, guest, openKey, clientFor, onOpen, onClose }: ClipViewProps) {
  const dialog = useDialog<HTMLDivElement>(onClose)
  const titleId = useId()
  const { event, client, refresh } = useEvent(events, openKey, clientFor, library)
  const clipId = event?.clipState === 'ready' && !tooLarge(event) ? event.clipId : null
  const { load, retry } = useClip(client, event?.cameraId ?? '', clipId, () => void refresh())

  // Retry and player controls can disappear while focused. Keep Tab inside the dialog.
  useEffect(() => {
    if (document.activeElement === document.body) dialog.ref.current?.focus()
  }, [dialog.ref, openKey, load.state, event?.clipState])

  if (!event) {
    if (!library) return null
    return (
      <div {...dialog} role="dialog" aria-modal="true" aria-labelledby={titleId} className="clip">
        <header className="clip-header">
          <h2 id={titleId}>Recording</h2>
          <IconButton icon="close" label="Close" onClick={onClose} />
        </header>
        <div className="clip-stage"><p role="status">{missingRecording}</p></div>
      </div>
    )
  }
  const index = events.findIndex(item => item.key === openKey)
  const older = index >= 0 ? events[index + 1] : undefined
  const newer = index > 0 ? events[index - 1] : undefined
  const title = `${library ? 'Recording' : eventLabel(event)}, ${event.cameraName}`
  const isGuest = guest(event.cameraId)

  return (
    <div {...dialog} role="dialog" aria-modal="true" aria-labelledby={titleId} className="clip">
      <header className="clip-header">
        <div aria-live="polite">
          <h2 id={titleId}>{title}</h2>
          <p className="muted">
            {new Date(event.timestamp).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'medium' })}
          </p>
        </div>
        <IconButton icon="close" label="Close" onClick={onClose} />
      </header>

      {load.state === 'ready' ? (
        // Several events can share one clip: each starts at its own place, without a new download.
        <Player key={`${event.key} ${load.url}`} url={load.url} event={event} allEvents={allEvents} clientFor={clientFor} />
      ) : (
        <Placeholder library={library} guest={isGuest} event={event} client={client} load={load} onRetry={retry} />
      )}

      <footer className="clip-footer">
        <div className="button-row">
          <IconButton icon="back" label={library ? 'Previous recording' : 'Previous event'} aria-disabled={!older} onClick={() => older && onOpen(older.key)} />
          <IconButton icon="next" label={library ? 'Next recording' : 'Next event'} aria-disabled={!newer} onClick={() => newer && onOpen(newer.key)} />
        </div>
        <div className="button-row">
          {!isGuest && event.clipBackedUp && event.clipState !== 'deleted' && <p className="muted">Saved to Drive</p>}
          {load.state === 'ready' && (
            <a className="button" href={load.url} download={clipFilename(event.cameraName, event.timestamp)}>
              <Icon name="download" size={20} />
              Download
            </a>
          )}
        </div>
      </footer>
    </div>
  )
}

type PlayerProps = Pick<ClipViewProps, 'allEvents' | 'clientFor'> & { url: string; event: DayEvent }

function Player({ url, event, allEvents, clientFor }: PlayerProps) {
  const videoRef = useRef<HTMLVideoElement>(null)
  const [playing, setPlaying] = useState(false)
  const [time, setTime] = useState(0)
  const [duration, setDuration] = useState(event.clipSeconds ?? 0)
  const [broken, setBroken] = useState(false)
  const [waiting, setWaiting] = useState(false)
  const [selected, setSelected] = useState<string[]>([])
  const tracks = useMemo(() => tracksFor(allEvents, event, duration, MAX_CLIP_BYTES), [allEvents, event, duration])
  const angles = tracks.filter(track => selected.includes(track.id))
  const instant = (event.clipStart ?? 0) + time * 1000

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
      <div className={angles.length ? 'clip-stage synced' : 'clip-stage'}>
        <div className="angle">
          {angles.length > 0 && <span className="tile-label">{event.cameraName}</span>}
          <video
            ref={videoRef}
            src={url}
            playsInline
            aria-label="Clip"
            onLoadedMetadata={begin}
            onTimeUpdate={syncTime}
            onWaiting={() => setWaiting(true)}
            onPlaying={() => setWaiting(false)}
            onSeeking={syncTime}
            onSeeked={syncTime}
            onEnded={() => setPlaying(false)}
            onPlay={() => setPlaying(true)}
            onPause={() => {
              syncTime()
              setPlaying(false)
            }}
            onError={() => setBroken(true)}
          />
        </div>
        {angles.map(track => (
          <SyncTrack key={track.id} track={track} client={clientFor(track.id)}
            instant={instant} playing={playing && !waiting} />
        ))}
      </div>
      {tracks.length > 0 && (
        <div className="chips small sync-picker" role="group" aria-label="Synchronized cameras">
          <span>Compare · {new Date(instant).toLocaleTimeString()}</span>
          {tracks.map(track => {
            const on = selected.includes(track.id)
            return (
              <button key={track.id} aria-pressed={on} disabled={!on && angles.length >= 3}
                onClick={() => setSelected(on ? selected.filter(id => id !== track.id) : [...angles.map(t => t.id), track.id])}>
                {track.name}
              </button>
            )
          })}
        </div>
      )}
      <div className="player">
        <IconButton
          icon={playing ? 'pause' : 'play'}
          label={playing ? 'Pause' : 'Play'}
          onClick={() => (playing ? videoRef.current?.pause() : play())}
        />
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
        <DisplayControls videoRef={videoRef} />
      </div>
    </>
  )
}

const missingRecording = 'This recording may have expired. Close the player and refresh the recordings list.'

interface PlaceholderProps {
  library: boolean
  guest: boolean
  event: DayEvent
  client: PerchClient | null
  load: ClipLoad
  onRetry: () => void
}

/** What to show while there is no clip to play: the photo of the event and one plain sentence. */
function Placeholder({ library, guest, event, client, load, onRetry }: PlaceholderProps) {
  const photo = useSnapshot(client, event.cameraId, !library && event.hasSnapshot ? event.id : null)
  return (
    <div className="clip-stage">
      {!library && photo && <img src={photo} alt="Photo of the event" />}
      <div className="clip-note">
        <ClipNote library={library} guest={guest} event={event} online={client !== null} load={load} onRetry={onRetry} />
      </div>
    </div>
  )
}

function ClipNote({ library, guest, event, online, load, onRetry }: Omit<PlaceholderProps, 'client'> & { online: boolean }) {
  // A held event may still contain the owner's backup state.
  if (guest && event.clipState !== 'recording' && (event.clipState !== 'ready' || event.clipId === null)) {
    return <p>No clip is available on the camera phone.</p>
  }
  switch (event.clipState) {
    case 'recording':
      if (library) return <p role="status">Recording in progress. Refresh the recordings list when it finishes.</p>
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
      return <p>{library ? missingRecording : 'There is no clip of this event.'}</p>
    case 'ready':
      if (library && event.clipId === null) return <p role="status">{missingRecording}</p>
      if (tooLarge(event)) {
        return <p>This clip is {formatBytes(event.clipBytes ?? 0)}, too large to play in a browser. Watch it in the Perch app on a phone.</p>
      }
      if (load.state === 'failed') {
        return (
          <>
            <p role="alert">{guest ? 'Could not load the clip from the camera phone.' : load.message}</p>
            {library && <p>If the recording is missing, close the player and refresh the recordings list.</p>}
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

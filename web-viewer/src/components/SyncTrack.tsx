import { useEffect, useRef, useState } from 'react'
import { useClip } from '../hooks/useMedia'
import type { PerchClient } from '../lib/api'
import type { DayEvent } from '../lib/day'

type Recording = DayEvent & { clipStart: number; clipSeconds: number; clipId: number }
export type Track = { id: string; name: string; clips: Recording[] }

/** A camera may report several events for one file. Use half-open intervals at segment boundaries. */
export function tracksFor(events: DayEvent[], main: DayEvent, duration: number, maxBytes: number) {
  const tracks = new Map<string, Track>()
  if (main.clipStart === null) return []
  const end = main.clipStart + duration * 1000
  const seen = new Set<string>()
  for (const event of events) {
    const { cameraId, cameraName, clipId, clipState, clipStart, clipSeconds, clipBytes } = event
    if (cameraId === main.cameraId || clipState !== 'ready' || clipId === null ||
        clipStart === null || !clipSeconds || (clipBytes ?? 0) > maxBytes ||
        clipStart >= end || clipStart + clipSeconds * 1000 <= main.clipStart) continue
    const key = cameraId + ':' + clipId
    if (seen.has(key)) continue
    seen.add(key)
    let track = tracks.get(cameraId)
    if (!track) tracks.set(cameraId, (track = { id: cameraId, name: cameraName, clips: [] }))
    track.clips.push({ ...event, clipStart, clipSeconds, clipId })
  }
  for (const track of tracks.values()) track.clips.sort((a, b) => b.clipStart - a.clipStart)
  return [...tracks.values()]
}

interface Props {
  track: Track
  client: PerchClient | null
  instant: number
  playing: boolean
}

export function SyncTrack({ track, client, instant, playing }: Props) {
  const clip = track.clips.find(c => c.clipStart <= instant && instant < c.clipStart + c.clipSeconds * 1000)
  const { load, retry } = useClip(client, track.id, clip?.clipId ?? null, () => {})
  return (
    <div className="angle">
      <span className="tile-label">{track.name}</span>
      {!clip ? <p>No recording at this time</p>
        : load.state === 'ready' ? (
          <Follower key={load.url} url={load.url} name={track.name}
            seconds={(instant - clip.clipStart) / 1000} playing={playing} />
        ) : load.state === 'failed' ? <button className="button" onClick={retry}>Retry clip</button>
        : <p>{client ? 'Loading clip…' : 'Camera offline'}</p>}
    </div>
  )
}

function Follower({ url, name, seconds, playing }: { url: string; name: string; seconds: number; playing: boolean }) {
  const ref = useRef<HTMLVideoElement>(null)
  const [ready, setReady] = useState(false)
  const [failed, setFailed] = useState(false)
  const [blocked, setBlocked] = useState(false)
  useEffect(() => {
    const video = ref.current
    if (!video || !ready || failed) return
    // Seek exactly while paused. During playback tolerate one timeupdate interval.
    if (Math.abs(video.currentTime - seconds) > (playing ? 0.3 : 0.01)) video.currentTime = seconds
  }, [seconds, playing, ready, failed])

  useEffect(() => {
    const video = ref.current
    if (!video || !ready || failed) return
    if (!playing || blocked) return video.pause()
    let active = true
    video.play().catch(() => { if (active) setBlocked(true) })
    return () => { active = false }
  }, [playing, ready, failed, blocked])

  if (failed) return <p>Cannot play this angle</p>
  return (
    <>
      <video ref={ref} muted playsInline src={url} aria-label={`Clip from ${name}`}
        onLoadedMetadata={() => setReady(true)} onError={() => setFailed(true)} />
      {blocked && <button className="button resume-angle" onClick={() => setBlocked(false)}>Resume angle</button>}
    </>
  )
}

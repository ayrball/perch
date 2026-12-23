import { useEffect, useRef } from 'react'
import { usePageInUse } from '../hooks/usePageInUse'
import { useWhepStream } from '../hooks/useWhepStream'
import type { LinkedCamera } from '../hooks/useCameraLinks'

/** Why there is no picture, in one or two plain sentences. */
function explain({ connection, camera }: LinkedCamera, streamError: string | null): string {
  switch (connection) {
    case 'connecting':
      return `Connecting to ${camera.name}`
    case 'offline':
      return `${camera.name} can't be reached. Still trying.`
    case 'unauthorized':
      return `${camera.name} has a new code. Paste it in Settings.`
    case 'rate_limited':
      return `${camera.name} had too many wrong codes. Trying again in a minute.`
    case 'online':
      return streamError ? `${streamError} Still trying.` : `Starting live video from ${camera.name}`
  }
}

interface LiveVideoProps {
  link: LinkedCamera
  /** Fill the space and cut off the edges, or show the whole picture. */
  fit: 'cover' | 'contain'
}

export function LiveVideo({ link, fit }: LiveVideoProps) {
  // A camera serves only a few viewers and gets warm from each, so a forgotten tab gives its place back.
  const inUse = usePageInUse()
  const { stream, error } = useWhepStream(inUse ? link.whepUrl : null, link.camera.token)
  const videoRef = useRef<HTMLVideoElement>(null)

  useEffect(() => {
    const video = videoRef.current
    if (!video) return
    video.srcObject = stream
    // React does not write the attribute, and browsers only start a muted video by themselves.
    video.muted = true
    if (stream) video.play().catch(() => undefined)
  }, [stream])

  return (
    <div className="live">
      <video
        ref={videoRef}
        autoPlay
        playsInline
        muted
        aria-label={`Live video from ${link.camera.name}`}
        style={{ objectFit: fit }}
        hidden={!stream}
      />
      {!stream && (
        <p className="live-note" role="status">
          {explain(link, error)}
        </p>
      )}
    </div>
  )
}

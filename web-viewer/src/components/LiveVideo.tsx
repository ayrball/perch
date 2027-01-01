import { useEffect, useRef, useState, type ReactNode, type RefObject } from 'react'
import { usePageInUse } from '../hooks/usePageInUse'
import { useWhepStream } from '../hooks/useWhepStream'
import type { LinkedCamera } from '../hooks/useCameraLinks'
import { NETWORK_PAUSED } from '../lib/cameraLink'
import { videoRect, type Rect } from '../lib/videoRect'

/** Why there is no picture, in one or two plain sentences. */
function explain({ connection, camera }: LinkedCamera, streamError: string | null): string {
  switch (connection) {
    case 'connecting':
      return `Connecting to ${camera.name}`
    case 'offline':
      return `${camera.name} can't be reached. Still trying.`
    case 'paused':
      return NETWORK_PAUSED
    case 'unauthorized':
      return `${camera.name} has a new code. Paste it in Settings.`
    case 'rate_limited':
      return `${camera.name} had too many wrong codes. Trying again in a minute.`
    case 'online':
      return streamError ? `${streamError} Still trying.` : `Starting live video from ${camera.name}`
  }
}

/** Follows the picture inside the video element, for example when the phone or the window turns. */
function usePicture(ref: RefObject<HTMLVideoElement | null>, stream: MediaStream | null): Rect | null {
  const [picture, setPicture] = useState<Rect | null>(null)
  useEffect(() => {
    const video = ref.current
    if (!video || !stream) return setPicture(null)
    const measure = () =>
      setPicture(old => {
        const next = videoRect(video.clientWidth, video.clientHeight, video.videoWidth, video.videoHeight)
        return JSON.stringify(old) === JSON.stringify(next) ? old : next
      })
    const observer = new ResizeObserver(measure)
    observer.observe(video)
    video.addEventListener('resize', measure)
    video.addEventListener('loadedmetadata', measure)
    measure()
    return () => {
      observer.disconnect()
      video.removeEventListener('resize', measure)
      video.removeEventListener('loadedmetadata', measure)
    }
  }, [ref, stream])
  return picture
}

interface LiveVideoProps {
  link: LinkedCamera
  /** Fill the space and cut off the edges, or show the whole picture. */
  fit: 'cover' | 'contain'
  /** Goes over the video. Gets the place of the picture, or null while there is none. */
  children?: false | null | ((picture: Rect | null, video: RefObject<HTMLVideoElement | null>) => ReactNode)
}

export function LiveVideo({ link, fit, children }: LiveVideoProps) {
  // A camera serves only a few viewers and gets warm from each, so a forgotten tab gives its place back.
  const inUse = usePageInUse()
  const [floating, setFloating] = useState(false)
  const { stream, error } = useWhepStream(
    inUse || floating ? link.whepUrl : null, link.camera.token, 'video', link.tunnel, link.client?.networkSignal, link.client?.signal,
  )
  const videoRef = useRef<HTMLVideoElement>(null)
  const picture = usePicture(videoRef, stream)
  const unavailable = link.status?.cameraUnavailable === true
  useEffect(() => {
    const video = videoRef.current!
    const enter = () => setFloating(true)
    const leave = () => setFloating(false)
    video.addEventListener('enterpictureinpicture', enter)
    video.addEventListener('leavepictureinpicture', leave)
    return () => {
      video.removeEventListener('enterpictureinpicture', enter)
      video.removeEventListener('leavepictureinpicture', leave)
    }
  }, [])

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
      {/* The stream is there before its first picture, or without one when the network blocks it. */}
      {(unavailable || !picture) && (
        <p className="live-note" role="status">
          {unavailable ? <strong>Camera unavailable. Not recording.</strong> : explain(link, error)}
        </p>
      )}
      {children && children(picture, videoRef)}
    </div>
  )
}

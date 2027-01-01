import { useEffect, useState, type RefObject } from 'react'
import { IconButton } from './IconButton'

export function DisplayControls({ videoRef }: { videoRef: RefObject<HTMLVideoElement | null> }) {
  const [full, setFull] = useState(false)
  const [pip, setPip] = useState(false)
  const [error, setError] = useState('')
  useEffect(() => {
    const video = videoRef.current
    const update = () => {
      setFull(!!document.fullscreenElement)
      setPip(!!video && document.pictureInPictureElement === video)
      setError('')
    }
    update()
    document.addEventListener('fullscreenchange', update)
    video?.addEventListener('enterpictureinpicture', update)
    video?.addEventListener('leavepictureinpicture', update)
    return () => {
      document.removeEventListener('fullscreenchange', update)
      video?.removeEventListener('enterpictureinpicture', update)
      video?.removeEventListener('leavepictureinpicture', update)
      if (document.fullscreenElement === document.documentElement) void document.exitFullscreen().catch(() => {})
      if (video && document.pictureInPictureElement === video) void document.exitPictureInPicture().catch(() => {})
    }
  }, [videoRef])

  const toggle = async (kind: 'pip' | 'full') => {
    const video = videoRef.current
    if (!video) return
    try {
      if (kind === 'pip') {
        if (pip) await document.exitPictureInPicture()
        else await video.requestPictureInPicture()
      } else if (full) await document.exitFullscreen()
      else {
        // Keep the clip controls, or the live view and its settings panels, in fullscreen.
        const host = video.closest('.clip') ?? document.documentElement
        await host.requestFullscreen()
      }
    } catch {
      setError(kind === 'pip' ? 'Picture-in-picture unavailable. Start the video and try again.' : 'Fullscreen unavailable.')
    }
  }

  return (
    <>
      {document.pictureInPictureEnabled && (
        <IconButton icon="pip" label={pip ? 'Exit picture-in-picture' : 'Picture-in-picture'} onClick={() => toggle('pip')} />
      )}
      {document.fullscreenEnabled && (
        <IconButton icon={full ? 'collapse' : 'expand'} label={full ? 'Exit fullscreen' : 'Fullscreen'} onClick={() => toggle('full')} />
      )}
      {error && <span role="alert" className="display-error">{error}</span>}
    </>
  )
}

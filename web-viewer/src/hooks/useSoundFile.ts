import { useEffect, useRef, useState } from 'react'

export type SoundState = 'idle' | 'loading' | 'playing' | 'failed'

/** Only one recording plays at a time on the whole page. */
let stopCurrent: (() => void) | null = null

/**
 * Plays a recording that needs the access token: it is downloaded at the first tap, kept while the
 * component is there, and freed after that.
 */
export function useSoundFile(download: (signal: AbortSignal) => Promise<Blob>) {
  const [state, setState] = useState<SoundState>('idle')
  const [time, setTime] = useState(0)
  const [duration, setDuration] = useState(0)
  const audio = useRef<HTMLAudioElement | null>(null)
  const loading = useRef<AbortController | null>(null)

  const stop = useRef(() => {
    loading.current?.abort()
    loading.current = null
    audio.current?.pause()
    setState('idle')
  }).current

  useEffect(
    () => () => {
      stop()
      if (stopCurrent === stop) stopCurrent = null
      if (audio.current) URL.revokeObjectURL(audio.current.src)
      audio.current = null
    },
    [stop],
  )

  const play = async () => {
    if (stopCurrent !== stop) stopCurrent?.()
    stopCurrent = stop
    const controller = new AbortController()
    loading.current = controller
    setState('loading')
    try {
      if (!audio.current) {
        const blob = await download(controller.signal)
        if (controller.signal.aborted) return
        const element = new Audio(URL.createObjectURL(blob))
        element.ontimeupdate = () => setTime(element.currentTime)
        element.onloadedmetadata = () => setDuration(Number.isFinite(element.duration) ? element.duration : 0)
        element.onended = () => {
          element.currentTime = 0
          setTime(0)
          setState('idle')
        }
        audio.current = element
      }
      await audio.current.play()
      if (!controller.signal.aborted) setState('playing')
    } catch {
      if (!controller.signal.aborted) setState('failed')
    }
  }

  return { state, time, duration, toggle: () => (state === 'playing' || state === 'loading' ? stop() : void play()) }
}

import { useCallback, useEffect, useRef, useState } from 'react'
import { describeError, type PerchClient } from '../lib/api'
import { createLimiter } from '../lib/limit'

/** The phone answers only a few requests at a time, so a long day must not ask for every photo at once. */
const SNAPSHOTS_AT_ONCE = 3
const limiters = new Map<string, ReturnType<typeof createLimiter>>()

function limiterFor(cameraId: string) {
  let limiter = limiters.get(cameraId)
  if (!limiter) limiters.set(cameraId, (limiter = createLimiter(SNAPSHOTS_AT_ONCE)))
  return limiter
}

/**
 * The photo of an event as an object URL, or null. <img> cannot send the access token, so it is
 * fetched first. The URL is revoked when the event changes or the component goes away.
 */
export function useSnapshot(client: PerchClient | null, cameraId: string, eventId: number | null): string | null {
  const [url, setUrl] = useState<string | null>(null)
  const made = useRef<string | null>(null)

  useEffect(
    () => () => {
      if (made.current) URL.revokeObjectURL(made.current)
      made.current = null
      setUrl(null)
    },
    [cameraId, eventId],
  )

  useEffect(() => {
    // A photo that is already here stays when the camera goes offline or changes address.
    if (!client || eventId === null || made.current) return
    const controller = new AbortController()
    const { signal } = controller
    limiterFor(cameraId)(() => client.getSnapshot(eventId, signal), signal)
      .then(blob => {
        if (signal.aborted) return
        made.current = URL.createObjectURL(blob)
        setUrl(made.current)
      })
      .catch(() => {
        // The row simply has no photo.
      })
    return () => controller.abort()
  }, [client, cameraId, eventId])

  return url
}

export type ClipLoad =
  | { state: 'idle' }
  | { state: 'loading'; received: number; total: number | null }
  | { state: 'ready'; url: string }
  | { state: 'failed'; message: string }

export interface Clip {
  load: ClipLoad
  retry: () => void
}

/** Downloads a clip into an object URL. Closing or changing the clip aborts it and frees the memory. */
export function useClip(
  client: PerchClient | null,
  cameraId: string,
  clipId: number | null,
  onError: () => void,
): Clip {
  const clip = `${cameraId}:${clipId}`
  const [current, setCurrent] = useState<{ clip: string; load: ClipLoad }>({ clip, load: { state: 'idle' } })
  const [attempt, setAttempt] = useState(0)
  const made = useRef<string | null>(null)
  const onErrorRef = useRef(onError)
  onErrorRef.current = onError

  useEffect(
    () => () => {
      if (made.current) URL.revokeObjectURL(made.current)
      made.current = null
      setCurrent({ clip: '', load: { state: 'idle' } })
    },
    [cameraId, clipId],
  )

  useEffect(() => {
    if (!client || clipId === null || made.current) return
    const controller = new AbortController()
    const { signal } = controller
    const setLoad = (load: ClipLoad) => setCurrent({ clip, load })
    let shown = 0
    setLoad({ state: 'loading', received: 0, total: null })
    client
      .getClip(clipId, signal, (received, total) => {
        // A long clip arrives in thousands of pieces; redraw only for visible steps.
        if (signal.aborted || received - shown < (total ?? 0) / 100) return
        shown = received
        setLoad({ state: 'loading', received, total })
      })
      .then(blob => {
        if (signal.aborted) return
        made.current = URL.createObjectURL(blob)
        setLoad({ state: 'ready', url: made.current })
      })
      .catch(error => {
        if (signal.aborted) return
        setLoad({ state: 'failed', message: describeError(error) })
        onErrorRef.current()
      })
    return () => controller.abort()
  }, [client, clip, clipId, attempt])

  const retry = useCallback(() => setAttempt(value => value + 1), [])
  // Right after a change this still holds the previous clip, whose URL is about to be revoked.
  return { load: current.clip === clip ? current.load : { state: 'idle' }, retry }
}

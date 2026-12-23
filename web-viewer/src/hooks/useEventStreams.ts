import { useEffect, useRef } from 'react'
import { HttpError, RateLimitedError, UnauthorizedError, type PerchEvent } from '../lib/api'
import { REFUSED_PAUSE_MS } from '../lib/cameraLink'
import { backoffDelay } from '../lib/whep'
import type { LinkedCamera } from './useCameraLinks'

/** A connection that ends sooner counts as a failure, so pages can't push each other out in a loop. */
export const STEADY_MS = 30_000

interface Listener {
  onEvent: (cameraId: string, event: PerchEvent) => void
  /** The connection is back after a gap, so events may have been missed. */
  onReconnect: (cameraId: string) => void
}

const pause = (delayMs: number, signal: AbortSignal) =>
  new Promise<void>(resolve => {
    const finish = () => {
      clearTimeout(timer)
      signal.removeEventListener('abort', finish)
      resolve()
    }
    const timer = setTimeout(finish, delayMs)
    signal.addEventListener('abort', finish)
  })

/** Hears of new events at once, over one connection for each reachable camera. */
export function useEventStreams(links: LinkedCamera[], enabled: boolean, listener: Listener): void {
  const linksRef = useRef(links)
  linksRef.current = links
  const listenerRef = useRef(listener)
  listenerRef.current = listener
  const running = useRef(new Map<string, AbortController>())

  const keyOf = ({ camera, client, whepUrl }: LinkedCamera) => (client ? `${camera.id} ${whepUrl} ${camera.token}` : null)
  const reachable = enabled ? links.map(keyOf).join() : ''

  useEffect(() => {
    const current = running.current
    const wanted = new Map<string, LinkedCamera>()
    if (reachable) {
      for (const link of linksRef.current) {
        const key = keyOf(link)
        if (key) wanted.set(key, link)
      }
    }
    for (const [key, controller] of current) {
      if (wanted.has(key)) continue
      controller.abort()
      current.delete(key)
    }
    for (const [key, link] of wanted) {
      if (current.has(key)) continue
      const controller = new AbortController()
      current.set(key, controller)
      void listen(link, controller.signal)
    }

    async function listen({ camera, client }: LinkedCamera, signal: AbortSignal) {
      let failures = 0
      let opened = 0
      while (client && !signal.aborted) {
        let since = Infinity
        const onOpen = () => {
          since = Date.now()
          if (opened++ > 0) listenerRef.current.onReconnect(camera.id)
        }
        try {
          await client.streamEvents(signal, onOpen, event => listenerRef.current.onEvent(camera.id, event))
        } catch (error) {
          if (signal.aborted) return
          const refused = error instanceof UnauthorizedError || error instanceof RateLimitedError
          // An older camera app does not have this. The day list still asks by itself.
          if (error instanceof HttpError && error.status === 404) return
          if (Date.now() - since > STEADY_MS) failures = 0
          await pause(refused ? REFUSED_PAUSE_MS : backoffDelay(failures++), signal)
        }
      }
    }
  }, [reachable])

  useEffect(() => {
    const current = running.current
    return () => {
      current.forEach(controller => controller.abort())
      current.clear()
    }
  }, [])
}

import { useEffect, useRef } from 'react'
import { HttpError, RateLimitedError, UnauthorizedError, type PerchClient, type PerchEvent } from '../lib/api'
import { REFUSED_PAUSE_MS } from '../lib/cameraLink'
import { backoffDelay } from '../lib/whep'
import type { LinkedCamera } from './useCameraLinks'

/** A connection that ends sooner counts as a failure, so pages can't push each other out in a loop. */
export const STEADY_MS = 30_000

interface Listener {
  onEvent: (cameraId: string, event: PerchEvent, signal: AbortSignal) => void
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
  const listenerRef = useRef(listener)
  listenerRef.current = listener
  const running = useRef(new Map<PerchClient, AbortController>())

  useEffect(() => {
    const current = running.current
    // A new client can have the same address and code without an intervening offline render.
    const wanted = new Map<PerchClient, LinkedCamera>()
    if (enabled) {
      for (const link of links) if (link.client) wanted.set(link.client, link)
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

    async function listen({ camera, client, pairing }: LinkedCamera, signal: AbortSignal) {
      let failures = 0
      let opened = 0
      if (!client || !pairing) return
      while (!signal.aborted && !client.inactive) {
        let since = Infinity
        const onOpen = () => {
          if (signal.aborted || client.inactive) return
          since = Date.now()
          if (opened++ > 0) listenerRef.current.onReconnect(camera.id)
        }
        try {
          await client.streamEvents(signal, onOpen, event => {
            if (!signal.aborted && !client.inactive) listenerRef.current.onEvent(camera.id, event, pairing.signal)
          })
        } catch (error) {
          if (signal.aborted || client.inactive) return
          const refused = error instanceof UnauthorizedError || error instanceof RateLimitedError
          // An older camera app does not have this. The day list still asks by itself.
          if (error instanceof HttpError && error.status === 404) return
          if (Date.now() - since > STEADY_MS) failures = 0
          await pause(refused ? REFUSED_PAUSE_MS : backoffDelay(failures++), signal)
        }
      }
    }
  }, [links, enabled])

  useEffect(() => {
    const current = running.current
    return () => {
      current.forEach(controller => controller.abort())
      current.clear()
    }
  }, [])
}

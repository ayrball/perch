import { useEffect, useState } from 'react'
import { backoffDelay, describeWhepError, whepConnect, whepDisconnect } from '../lib/whep'

export type StreamState = 'idle' | 'connecting' | 'live' | 'reconnecting'

/** ICE "disconnected" is often transient (Wi-Fi roam, brief loss); give it time to recover. */
export const DISCONNECT_GRACE_MS = 4000

export interface WhepStream {
  stream: MediaStream | null
  state: StreamState
  error: string | null
}

/** Watches the camera's live video while `whepUrl` is set, and reconnects by itself. */
export function useWhepStream(whepUrl: string | null, token: string): WhepStream {
  const [stream, setStream] = useState<MediaStream | null>(null)
  const [state, setState] = useState<StreamState>(whepUrl ? 'connecting' : 'idle')
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    setStream(null)
    setError(null)
    if (!whepUrl) {
      setState('idle')
      return
    }
    setState('connecting')

    let stopped = false
    let failures = 0
    let retryTimer: ReturnType<typeof setTimeout> | undefined
    let teardownCurrent: () => void = () => {}
    let failCurrent: (message: string) => void = () => {}

    const connect = () => {
      const pc = new RTCPeerConnection()
      const media = new MediaStream()
      const abort = new AbortController()
      let resourceUrl: string | null = null
      let graceTimer: ReturnType<typeof setTimeout> | undefined
      let finished = false

      const teardown = () => {
        if (finished) return
        finished = true
        abort.abort()
        clearTimeout(graceTimer)
        pc.onconnectionstatechange = null
        pc.ontrack = null
        pc.close()
        if (resourceUrl) void whepDisconnect(resourceUrl, token)
      }

      const fail = (message: string) => {
        if (finished || stopped) return
        teardown()
        setStream(null)
        setError(message)
        setState('reconnecting')
        retryTimer = setTimeout(connect, backoffDelay(failures))
        failures++
      }

      teardownCurrent = teardown
      failCurrent = fail

      pc.ontrack = event => {
        media.addTrack(event.track)
        setStream(media)
      }

      pc.onconnectionstatechange = () => {
        const next = pc.connectionState
        if (next === 'connected') {
          clearTimeout(graceTimer)
          graceTimer = undefined
          failures = 0
          setError(null)
          setState('live')
        } else if (next === 'disconnected') {
          graceTimer ??= setTimeout(() => fail('The live video was interrupted.'), DISCONNECT_GRACE_MS)
        } else if (next === 'failed' || next === 'closed') {
          fail('The live video was interrupted.')
        }
      }

      whepConnect(pc, whepUrl, token, { signal: abort.signal })
        .then(session => {
          resourceUrl = session.resourceUrl
          // The page may have been torn down while the answer was in flight.
          if (finished && resourceUrl) void whepDisconnect(resourceUrl, token)
        })
        .catch(err => fail(describeWhepError(err)))
    }

    // Closing the tab must end the server-side session; the DELETE uses fetch keepalive.
    const onPageHide = () => failCurrent('The page was hidden.')
    window.addEventListener('pagehide', onPageHide)

    connect()

    return () => {
      stopped = true
      window.removeEventListener('pagehide', onPageHide)
      clearTimeout(retryTimer)
      teardownCurrent()
    }
  }, [whepUrl, token])

  return { stream, state, error }
}

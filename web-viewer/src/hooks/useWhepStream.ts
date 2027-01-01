import { useEffect, useState } from 'react'
import type { Tunnel } from '../lib/tunnel'
import { backoffDelay, describeWhepError, whepConnect, type LiveMedia, type WhepSession } from '../lib/whep'

export type StreamState = 'idle' | 'connecting' | 'live' | 'reconnecting'

/** ICE "disconnected" is often transient (Wi-Fi roam, brief loss); give it time to recover. */
export const DISCONNECT_GRACE_MS = 4000

export interface WhepStream {
  stream: MediaStream | null
  state: StreamState
  /** Sends this page's microphone while a sound connection is open. */
  sender: RTCRtpSender | null
  error: string | null
}

/** Receives the camera's live video or sound while `whepUrl` is set, and reconnects by itself. */
export function useWhepStream(
  whepUrl: string | null,
  token: string,
  media: LiveMedia = 'video',
  tunnel: Tunnel | null = null,
  networkSignal?: AbortSignal,
  // Ends negotiation and playback. Only the original network signal governs the session DELETE.
  clientSignal?: AbortSignal,
): WhepStream {
  const [stream, setStream] = useState<MediaStream | null>(null)
  const [sender, setSender] = useState<RTCRtpSender | null>(null)
  const [state, setState] = useState<StreamState>(whepUrl ? 'connecting' : 'idle')
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    setStream(null)
    setSender(null)
    setError(null)
    if (!whepUrl || networkSignal?.aborted || clientSignal?.aborted) {
      setState('idle')
      return
    }
    setState('connecting')

    const interrupted = `The live ${media} was interrupted.`
    let stopped = false
    let failures = 0
    let retryTimer: ReturnType<typeof setTimeout> | undefined
    let teardownCurrent: () => void = () => {}
    let failCurrent: (message: string) => void = () => {}

    const connect = () => {
      if (stopped) return
      const pc = new RTCPeerConnection(tunnel ? { iceServers: tunnel.iceServers } : undefined)
      const received = new MediaStream()
      const abort = new AbortController()
      let session: WhepSession | undefined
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
        void session?.disconnect()
      }

      const fail = (message: string) => {
        if (finished || stopped) return
        teardown()
        setStream(null)
        setSender(null)
        setError(message)
        setState('reconnecting')
        retryTimer = setTimeout(connect, backoffDelay(failures))
        failures++
      }

      teardownCurrent = teardown
      failCurrent = fail

      pc.ontrack = event => {
        if (finished) return
        received.addTrack(event.track)
        setStream(received)
      }

      pc.onconnectionstatechange = () => {
        if (finished) return
        const next = pc.connectionState
        if (next === 'connected') {
          clearTimeout(graceTimer)
          graceTimer = undefined
          failures = 0
          setError(null)
          setState('live')
        } else if (next === 'disconnected') {
          graceTimer ??= setTimeout(() => fail(interrupted), DISCONNECT_GRACE_MS)
        } else if (next === 'failed' || next === 'closed') {
          fail(interrupted)
        }
      }

      whepConnect(pc, whepUrl, token, { media, signal: abort.signal, tunnel, networkSignal })
        .then(connected => {
          session = connected
          // The page may have been torn down while the answer was in flight.
          if (!finished) setSender(session.sender)
          else void session.disconnect()
        })
        .catch(err => fail(describeWhepError(err)))
    }

    // Closing the tab must end the server-side session; the DELETE uses fetch keepalive.
    const onPageHide = () => failCurrent('The page was hidden.')
    window.addEventListener('pagehide', onPageHide)

    const stop = () => {
      stopped = true
      networkSignal?.removeEventListener('abort', stop)
      clientSignal?.removeEventListener('abort', stop)
      window.removeEventListener('pagehide', onPageHide)
      clearTimeout(retryTimer)
      teardownCurrent()
    }
    networkSignal?.addEventListener('abort', stop)
    clientSignal?.addEventListener('abort', stop)
    connect()
    return stop
  }, [whepUrl, token, media, tunnel, networkSignal, clientSignal])

  return { stream, sender, state, error }
}

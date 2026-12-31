import { useCallback, useEffect, useRef, useState } from 'react'
import type { Tunnel } from '../lib/tunnel'
import { useWhepStream } from './useWhepStream'

export type Talk = 'off' | 'connecting' | 'on'

/** Browsers only give a page the microphone over https or on localhost. */
export const canTalk = (): boolean => window.isSecureContext === true && !!navigator.mediaDevices?.getUserMedia

function describeMicError(error: unknown): string {
  const name = error instanceof DOMException ? error.name : ''
  if (name === 'NotAllowedError') return 'This browser does not let the page use the microphone.'
  if (name === 'NotFoundError') return 'No microphone was found.'
  return 'The microphone could not start.'
}

/**
 * Live sound of one camera, both ways. The connection is only open while you listen or talk, and
 * the microphone is only on while you talk.
 */
export function useSound(
  whepUrl: string | null, token: string, canHear: boolean, tunnel: Tunnel | null = null, networkSignal?: AbortSignal,
  clientSignal?: AbortSignal,
) {
  const [listening, listen] = useState(false)
  const setListening = (on: boolean) => {
    if (!networkSignal?.aborted && !clientSignal?.aborted) listen(on)
  }
  const [asked, setAsked] = useState(false)
  const [mic, setMic] = useState<MediaStreamTrack | null>(null)
  const [micError, setMicError] = useState<string | null>(null)
  const micRef = useRef<MediaStreamTrack | null>(null)
  /** Goes up with every press and release, so a microphone that starts too late is turned off again. */
  const press = useRef(0)

  const open = listening || asked
  const { stream, sender, state, error } = useWhepStream(open ? whepUrl : null, token, 'sound', tunnel, networkSignal, clientSignal)

  const stopTalking = useCallback(() => {
    press.current++
    micRef.current?.stop()
    micRef.current = null
    setMic(null)
    setAsked(false)
  }, [])

  const startTalking = useCallback(async () => {
    if (!whepUrl || networkSignal?.aborted || clientSignal?.aborted) return
    const mine = ++press.current
    setMicError(null)
    setAsked(true)
    try {
      const media = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
      })
      const [track] = media.getAudioTracks()
      if (mine !== press.current) return track.stop()
      track.onended = stopTalking
      micRef.current = track
      setMic(track)
    } catch (reason) {
      if (mine !== press.current) return
      stopTalking()
      setMicError(describeMicError(reason))
    }
  }, [stopTalking, whepUrl, networkSignal, clientSignal])

  // Also after a reconnect: the new connection starts without a microphone.
  useEffect(() => {
    sender?.replaceTrack(mic).catch(() => undefined)
  }, [sender, mic])

  useEffect(() => {
    if (!canHear) listen(false)
  }, [canHear])

  useEffect(() => {
    if (!whepUrl) stopTalking()
  }, [whepUrl, stopTalking])

  useEffect(() => {
    const stopAll = () => {
      listen(false)
      stopTalking()
    }
    const onVisibility = () => {
      if (document.hidden) stopAll()
    }
    document.addEventListener('visibilitychange', onVisibility)
    window.addEventListener('pagehide', stopAll)
    if (networkSignal?.aborted || clientSignal?.aborted) stopAll()
    else {
      networkSignal?.addEventListener('abort', stopAll)
      clientSignal?.addEventListener('abort', stopAll)
    }
    return () => {
      networkSignal?.removeEventListener('abort', stopAll)
      clientSignal?.removeEventListener('abort', stopAll)
      document.removeEventListener('visibilitychange', onVisibility)
      window.removeEventListener('pagehide', stopAll)
      stopTalking()
    }
  }, [stopTalking, networkSignal, clientSignal])

  const talk: Talk = !asked ? 'off' : mic && state === 'live' ? 'on' : 'connecting'
  return { listening, setListening, talk, startTalking, stopTalking, stream, state, error: micError ?? error }
}

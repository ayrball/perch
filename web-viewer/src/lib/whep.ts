import { requestAbort } from './api'
import type { Tunnel } from './tunnel'

export const ICE_GATHER_TIMEOUT_MS = 2000
/** A blocked server is only given up after many seconds. */
const AWAY_GATHER_TIMEOUT_MS = 6000
/** The relay is the last address to come, and the one that always works. */
const AFTER_RELAY_MS = 200
const BACKOFF_BASE_MS = 1000
const BACKOFF_MAX_MS = 15000

export class WhepError extends Error {}

export class WhepAuthError extends WhepError {
  constructor() {
    super('The camera refused the saved code.')
  }
}

export function describeWhepError(error: unknown): string {
  return error instanceof WhepError ? error.message : 'The live connection could not start.'
}

/** 1s, 2s, 4s, 8s, then 15s. `attempt` is the number of failures so far, starting at 0. */
export function backoffDelay(attempt: number): number {
  return Math.min(BACKOFF_BASE_MS * 2 ** attempt, BACKOFF_MAX_MS)
}

/** Resolves once ICE gathering completes, or after `timeoutMs`, whichever comes first. */
export function waitForIceGathering(
  pc: RTCPeerConnection,
  options: { away?: boolean; timeoutMs?: number } = {},
): Promise<void> {
  const { away = false } = options
  const timeoutMs = options.timeoutMs ?? (away ? AWAY_GATHER_TIMEOUT_MS : ICE_GATHER_TIMEOUT_MS)
  if (pc.iceGatheringState === 'complete') return Promise.resolve()
  return new Promise(resolve => {
    const finish = () => {
      clearTimeout(timer)
      pc.removeEventListener('icegatheringstatechange', onChange)
      pc.removeEventListener('icecandidate', onCandidate)
      resolve()
    }
    const onChange = () => {
      if (pc.iceGatheringState === 'complete') finish()
    }
    const onCandidate = ({ candidate }: RTCPeerConnectionIceEvent) => {
      if (!away || !candidate?.candidate.includes(' typ relay')) return
      clearTimeout(timer)
      timer = setTimeout(finish, AFTER_RELAY_MS)
    }
    let timer = setTimeout(finish, timeoutMs)
    pc.addEventListener('icecandidate', onCandidate)
    pc.addEventListener('icegatheringstatechange', onChange)
  })
}

/** Sound has a connection of its own, so nobody opens the phone's microphone only by watching. */
export type LiveMedia = 'video' | 'sound'

export interface WhepSession {
  /** Sends this page's microphone. Only for sound. */
  sender: RTCRtpSender | null
  /** Absolute URL of the session resource to DELETE on teardown, if the server provided one. */
  resourceUrl: string | null
}

function headers(token: string, base: Record<string, string> = {}): Record<string, string> {
  return { ...base, Authorization: `Bearer ${token}` }
}

/**
 * Resolves the session resource, treating a missing or unparsable Location as "no resource".
 * The DELETE carries the token, so an address outside this camera's own endpoint is ignored too.
 */
function resolveResource(location: string | null, endpoint: string): string | null {
  if (!location) return null
  try {
    const base = new URL(endpoint)
    const resource = new URL(location, base)
    const own = resource.origin === base.origin && resource.pathname.startsWith(`${base.pathname}/`)
    return own ? resource.toString() : null
  } catch {
    return null
  }
}

/**
 * Negotiates a WHEP session (non-trickle ICE) on `pc`: receive-only video, or sound both ways.
 * POST the SDP offer, expect 201 with the answer SDP and a Location header.
 */
export async function whepConnect(
  pc: RTCPeerConnection,
  whepUrl: string,
  token: string,
  options: {
    media?: LiveMedia
    iceTimeoutMs?: number
    signal?: AbortSignal
    networkSignal?: AbortSignal
    tunnel?: Tunnel | null
  } = {},
): Promise<WhepSession> {
  const { tunnel, networkSignal, signal } = options
  const send = tunnel?.fetch ?? fetch
  const sound = options.media === 'sound'
  const transceiver = sound
    ? pc.addTransceiver('audio', { direction: 'sendrecv' })
    : pc.addTransceiver('video', { direction: 'recvonly' })

  await pc.setLocalDescription(await pc.createOffer())
  await waitForIceGathering(pc, { away: !!tunnel, timeoutMs: options.iceTimeoutMs })

  const offerSdp = pc.localDescription?.sdp
  if (!offerSdp) throw new WhepError(`This browser could not start live ${sound ? 'sound' : 'video'}.`)

  const request = requestAbort(signal, networkSignal)
  try {
    if (request.signal.aborted) throw new DOMException('Aborted', 'AbortError')
    let response: Response
    try {
      response = await send(whepUrl, {
        method: 'POST',
        headers: headers(token, { 'Content-Type': 'application/sdp' }),
        body: offerSdp,
        signal: request.signal,
        redirect: 'error',
      })
    } catch (error) {
      if (request.signal.aborted) throw error
      throw new WhepError('The camera can\'t be reached.')
    }

    if (response.status === 401 || response.status === 403) throw new WhepAuthError()
    if (response.status === 503) {
      throw new WhepError(
        sound ? 'Two people already listen or talk to this camera.' : 'Too many people are watching this camera.',
      )
    }
    if (response.status !== 201) {
      throw new WhepError(`The camera answered with an error (${response.status}).`)
    }

    const resourceUrl = resolveResource(response.headers.get('Location'), whepUrl)

    try {
      const answerSdp = await response.text()
      if (request.signal.aborted) throw new DOMException('Aborted', 'AbortError')
      await pc.setRemoteDescription({ type: 'answer', sdp: answerSdp })
    } catch {
      if (resourceUrl) await whepDisconnect(resourceUrl, token, tunnel, networkSignal)
      throw new WhepError('The camera sent an invalid answer.')
    }

    return { resourceUrl, sender: sound ? transceiver.sender : null }
  } finally {
    request.detach()
  }
}

/** Best-effort DELETE of the WHEP session resource. */
export async function whepDisconnect(
  resourceUrl: string, token: string, tunnel?: Tunnel | null, networkSignal?: AbortSignal,
): Promise<void> {
  if (networkSignal?.aborted) return
  try {
    await (tunnel?.fetch ?? fetch)(resourceUrl, {
      method: 'DELETE', keepalive: true, redirect: 'error', headers: headers(token), signal: networkSignal,
    })
  } catch {
    // The server expires abandoned sessions on its own.
  }
}

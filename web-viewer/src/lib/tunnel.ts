import { forgetAttempts, publicMode, viewerTicket } from './account'
import { isGuestCode, NetworkError } from './api'
import { awayKeys, canSeal, type AwayKeys } from './awayKeys'
import { tunnelRequestAllowed, waitForIceGathering } from './whep'

/**
 * The way to a camera on another network. The Perch service passes on one sealed offer and one
 * sealed answer. After that every request goes through an encrypted connection to the camera phone
 * and comes out at its own control API. ViewerTunnels.kt in the Android app does the same.
 */
export interface Tunnel {
  /** Only a name, so that addresses made with it can be compared. Each tunnel has its own. */
  readonly origin: string
  /** Live video and sound have connections of their own and need the same servers. */
  readonly iceServers: RTCIceServer[]
  /** Like the browser's fetch, for addresses that start with `origin`. */
  readonly fetch: (url: string, init?: RequestInit) => Promise<Response>
  /** Called once, when the connection is lost. Not after close(). */
  onLost: (() => void) | null
  close: () => void
}

const OPEN_MS = 20_000
const CONNECT_MS = 20_000
const LOST_MS = 5000
/** The relay access that came with the tunnel ends some hours later. */
const MAX_AGE_MS = 6 * 3600_000
/** Every WebRTC version accepts messages of this size. */
const MESSAGE_BYTES = 16 * 1024
const CONFIRM_BYTES = 128 * 1024
const MAX_HEAD_BYTES = 64 * 1024

type Bytes = Uint8Array<ArrayBuffer>

/** The phone serves this page over http, where a browser lacks what a tunnel needs. */
export const canTunnel = (): boolean => canSeal() && typeof RTCPeerConnection === 'function'

let opened = 0

/** Longer than this nobody waits for a camera on one connection. */
const ABSENT_MS = 2 * 60_000
/** With an account each new connection costs a ticket, and a day has only 60. */
const ABSENT_ACCOUNT_MS = 30 * 60_000
/** Cameras that are not at the service now. One open connection hears when each comes back. */
const absent = new Map<string, WebSocket>()

/** The browser refuses the whole list for one address that it can't read, or a relay without a name and a password. */
export function usableServers(list: unknown): RTCIceServer[] {
  if (!Array.isArray(list)) return []
  return (list as Partial<RTCIceServer & { urls: string[] }>[]).flatMap(server => {
    const { username, credential } = server ?? {}
    const urls = (Array.isArray(server?.urls) ? server.urls : []).filter(
      url =>
        typeof url === 'string' &&
        /^(stun|turns?):[A-Za-z0-9.-]{1,253}(:\d{1,5})?(\?transport=(udp|tcp))?$/.test(url) &&
        (url.startsWith('stun:') || (Boolean(username) && Boolean(credential))),
    )
    return urls.length === 0 ? [] : [username && credential ? { urls, username, credential } : { urls }]
  })
}

/** Called with the code of a camera that was away and can be reached again. */
export const cameraBack = new Set<(token: string) => void>()

/** After sleep or on another network a waiting connection can be dead without a word, so the next search opens a new one. */
export function stopWaiting(): void {
  for (const socket of [...absent.values()]) socket.onclose?.(new CloseEvent('close'))
}

/** Waits on the open connection, which costs nothing, in place of asking the service every few seconds. */
function waitForCamera(room: string, token: string, socket: WebSocket, pairing?: AbortSignal): void {
  const end = () => {
    clearTimeout(timer)
    pairing?.removeEventListener('abort', end)
    if (absent.get(room) === socket) absent.delete(room)
    socket.onmessage = socket.onclose = socket.onerror = null
    socket.close()
  }
  const timer = setTimeout(end, publicMode() ? ABSENT_ACCOUNT_MS : ABSENT_MS)
  absent.set(room, socket)
  pairing?.addEventListener('abort', end)
  socket.onclose = socket.onerror = end
  socket.onmessage = event => {
    if (absent.get(room) !== socket || !String(event.data).includes('"ready"')) return
    end()
    forgetAttempts(room)
    cameraBack.forEach(listener => listener(token))
  }
}

export async function openTunnel(
  service: string, token: string, signal: AbortSignal, pairing?: AbortSignal,
): Promise<Tunnel> {
  const keys = await awayKeys(token)
  if (signal.aborted || absent.has(keys.room)) throw new NetworkError()
  const ticket = publicMode() ? await viewerTicket(service, keys.room, signal, isGuestCode(token)) : null
  if (signal.aborted) throw new NetworkError()

  let pc: RTCPeerConnection | null = null
  const cleanUp: (() => void)[] = []
  try {
    const tunnel = await new Promise<Tunnel>((resolve, reject) => {
      const fail = () => reject(new NetworkError())
      signal.addEventListener('abort', fail)
      cleanUp.push(() => signal.removeEventListener('abort', fail))
      let timer = setTimeout(fail, OPEN_MS)
      cleanUp.push(() => clearTimeout(timer))

      const introduced = (connection: RTCPeerConnection, iceServers: RTCIceServer[]) => {
        clearTimeout(timer)
        timer = setTimeout(fail, CONNECT_MS)
        const check = () => {
          if (connection.connectionState === 'connected') resolve(tunnelOver(connection, iceServers))
          else if (connection.connectionState === 'failed') fail()
        }
        connection.onconnectionstatechange = check
        check()
      }

      const socket = introduce(service, keys, ticket, {
        signal,
        createConnection: iceServers => (pc = new RTCPeerConnection({ iceServers })),
        introduced,
        fail,
        absent: () => {
          // Waiting outlives a failed search, but never the pairing that requested it.
          if (!signal.aborted && !pairing?.aborted) waitForCamera(keys.room, token, socket, pairing)
          fail()
        },
      })
      // The two devices need no introduction any more.
      cleanUp.push(() => absent.get(keys.room) !== socket && socket.close())
    })
    forgetAttempts(keys.room)
    return tunnel
  } catch (error) {
    ;(pc as RTCPeerConnection | null)?.close()
    throw error
  } finally {
    cleanUp.forEach(step => step())
  }
}

interface Introduction {
  signal: AbortSignal
  createConnection: (iceServers: RTCIceServer[]) => RTCPeerConnection
  introduced: (pc: RTCPeerConnection, iceServers: RTCIceServer[]) => void
  fail: () => void
  absent: () => void
}

function introduce(service: string, keys: AwayKeys, ticket: string | null, { signal, createConnection, introduced, fail, absent }: Introduction): WebSocket {
  const socket = new WebSocket(`${service.replace(/^http/, 'ws')}/v1/rooms/${keys.room}/viewer`, [
    'perch1',
    `key.${keys.auth}`,
    ...(ticket ? [`ticket.${ticket}`] : []),
  ])
  let pc: RTCPeerConnection | null = null
  let iceServers: RTCIceServer[] = []
  let offer: string | null = null

  const onMessage = async (message: Record<string, unknown>) => {
    if (signal.aborted) return
    if (message.t === 'away') return absent()
    if (message.t === 'ready') {
      if (!pc) {
        iceServers = usableServers(message.ice)
        pc = createConnection(iceServers)
        // An offer needs something to offer.
        pc.createDataChannel('hold')
        await pc.setLocalDescription(await pc.createOffer())
        await waitForIceGathering(pc, { away: true })
        offer = await keys.sealOffer(pc.localDescription!.sdp)
      }
      // A second "ready" is a camera that came back, for example on another network.
      if (offer && !signal.aborted) socket.send(JSON.stringify({ t: 'offer', data: offer }))
    } else if (message.t === 'answer' && pc && offer && !pc.remoteDescription) {
      const sdp = await keys.openAnswer(String(message.data), offer)
      if (sdp === null || signal.aborted) return
      await pc.setRemoteDescription({ type: 'answer', sdp })
      // Asking again now would make the camera drop the tunnel that is opening.
      offer = null
      if (!signal.aborted) introduced(pc, iceServers)
    }
  }

  let last = Promise.resolve()
  socket.onmessage = event => {
    // One after the other: an answer must not overtake the offer it belongs to.
    last = last.then(() => onMessage(JSON.parse(String(event.data)) as Record<string, unknown>)).catch(fail)
  }
  socket.onerror = fail
  socket.onclose = () => {
    if (!pc?.remoteDescription) fail()
  }
  return socket
}

function tunnelOver(pc: RTCPeerConnection, iceServers: RTCIceServer[]): Tunnel {
  const requests = new Set<() => void>()
  let closed = false
  let lost: ReturnType<typeof setTimeout> | undefined

  const close = () => {
    if (closed) return
    closed = true
    clearTimeout(lost)
    clearTimeout(age)
    pc.onconnectionstatechange = null
    requests.forEach(end => end())
    pc.close()
  }
  const lose = () => {
    if (closed) return
    close()
    tunnel.onLost?.()
  }
  const age = setTimeout(lose, MAX_AGE_MS)

  pc.onconnectionstatechange = () => {
    const state = pc.connectionState
    clearTimeout(lost)
    if (state === 'disconnected') lost = setTimeout(lose, LOST_MS)
    else if (state === 'failed' || state === 'closed') lose()
  }

  const tunnel: Tunnel = {
    origin: `http://away-${++opened}.invalid`,
    iceServers,
    onLost: null,
    close,
    fetch: async (url, init) => {
      if (closed || !tunnelRequestAllowed(tunnel, init)) throw new NetworkError()
      return httpOver(pc.createDataChannel('http'), url, init, requests)
    },
  }
  return tunnel
}

function requestHead(url: string, init: RequestInit, bodyBytes: number): string {
  const { pathname, search } = new URL(url)
  const headers = new Headers(init.headers)
  headers.set('Host', 'camera')
  headers.set('Connection', 'close')
  headers.set('X-Perch-Away', '1')
  if (bodyBytes > 0 || (init.method ?? 'GET') === 'POST') headers.set('Content-Length', String(bodyBytes))
  const lines = [`${init.method ?? 'GET'} ${pathname}${search} HTTP/1.1`]
  headers.forEach((value, name) => lines.push(`${name}: ${value}`))
  return `${lines.join('\r\n')}\r\n\r\n`
}

/** One HTTP request over one data channel. See TunnelPipe.kt for the messages. */
export function httpOver(
  channel: RTCDataChannel,
  url: string,
  init: RequestInit = {},
  running: Set<() => void> = new Set(),
): Promise<Response> {
  const { signal } = init
  channel.binaryType = 'arraybuffer'

  return new Promise<Response>((resolve, reject) => {
    const waiting: Bytes[] = []
    let head: Bytes | null = new Uint8Array(0)
    /** Bytes of the body that are still to come. Infinity when the camera did not say. */
    let left = Infinity
    let ended = false
    let broken: Error | null = null
    let wake: () => void = () => {}
    let unconfirmed = 0

    const finish = (error: Error | null) => {
      if (ended) return
      ended = true
      broken = error
      running.delete(drop)
      signal?.removeEventListener('abort', abort)
      channel.onopen = channel.onmessage = channel.onclose = channel.onerror = null
      channel.close()
      if (head) reject(error ?? new NetworkError())
      wake()
    }
    const drop = () => finish(new NetworkError())
    const abort = () => finish(new DOMException('Aborted', 'AbortError'))
    // An answer without a length lasts until its end; one with a length must be complete.
    const end = () => finish(head || (left > 0 && left !== Infinity) ? new NetworkError() : null)

    /** Tells the camera how much was used, so it never sends more than this page can take. */
    const confirm = (bytes: number) => {
      unconfirmed += bytes
      if (unconfirmed < CONFIRM_BYTES || ended) return
      channel.send(`a${unconfirmed}`)
      unconfirmed = 0
    }

    const body = () =>
      new ReadableStream<Bytes>(
        {
          async pull(controller) {
            while (waiting.length === 0 && !ended) await new Promise<void>(next => (wake = next))
            const chunk = waiting.shift()
            if (chunk) {
              confirm(chunk.length)
              controller.enqueue(chunk)
            } else if (broken) controller.error(broken)
            else controller.close()
          },
          cancel: () => finish(null),
        },
        { highWaterMark: 0 },
      )

    const onBody = (bytes: Bytes) => {
      const chunk = bytes.length > left ? bytes.slice(0, left) : bytes
      left -= chunk.length
      if (chunk.length > 0) waiting.push(chunk)
      wake()
      if (left <= 0) finish(null)
    }

    const onHead = (bytes: Bytes) => {
      const all = new Uint8Array([...head!, ...bytes])
      const text = new TextDecoder('latin1').decode(all)
      const length = text.indexOf('\r\n\r\n')
      if (length < 0) {
        head = all
        if (all.length > MAX_HEAD_BYTES) drop()
        return
      }
      const [first, ...lines] = text.slice(0, length).split('\r\n')
      const status = Number(/^HTTP\/1\.[01] (\d{3})/.exec(first)?.[1])
      // The camera never redirects, and a redirect must never carry the code to another address.
      if (!(status >= 200 && status < 300) && !(status >= 400 && status < 600)) return drop()
      const headers = new Headers()
      try {
        for (const line of lines) headers.append(line.slice(0, line.indexOf(':')), line.slice(line.indexOf(':') + 1).trim())
      } catch {
        return drop()
      }
      if (headers.has('Content-Length')) left = Number(headers.get('Content-Length')) || 0
      head = null
      confirm(length + 4)
      resolve(new Response(status === 204 ? null : body(), { status, headers }))
      onBody(all.slice(length + 4))
    }

    const send = () => {
      const content = new TextEncoder().encode(typeof init.body === 'string' ? init.body : '')
      const request = new Uint8Array([...new TextEncoder().encode(requestHead(url, init, content.length)), ...content])
      for (let at = 0; at < request.length; at += MESSAGE_BYTES) channel.send(request.slice(at, at + MESSAGE_BYTES))
    }

    running.add(drop)
    signal?.addEventListener('abort', abort)
    channel.onmessage = ({ data }: MessageEvent<string | ArrayBuffer>) => {
      if (typeof data === 'string') {
        if (data === 'e') end()
      } else if (head) onHead(new Uint8Array(data))
      else onBody(new Uint8Array(data))
    }
    channel.onclose = end
    channel.onerror = drop
    channel.onopen = () => {
      try {
        send()
      } catch {
        drop()
      }
    }
    if (signal?.aborted) abort()
    else if (channel.readyState === 'open') channel.onopen(new Event('open') as RTCDataChannelEventMap['open'])
  })
}

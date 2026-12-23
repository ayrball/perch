import { vi } from 'vitest'
import type { CameraSettings, PerchEvent, Status, StoredMessage } from '../lib/api'
import { whepFetchMock } from './fakeRtc'
import { jsonResponse, makeMessage, makeSettings, makeStatus } from './fixtures'

/** One fake camera phone. Change its fields during a test to change what it answers. */
export interface FakePhone {
  status: Status
  token: string
  events: PerchEvent[]
  settings: CameraSettings
  /** Status code for POST /api/settings instead of saving. */
  refuseSettings: number | null
  clip: () => Response
  messages: StoredMessage[]
  /** What the phone was asked to say, by text or by message id. */
  said: string[]
  /** Sends a new event to everybody who reads the event stream. */
  announce: (event: PerchEvent) => void
  /** Ends the open event streams, like a phone that restarts. */
  dropStreams: () => void
  streams: Set<ReadableStreamDefaultController<Uint8Array>>
}

export function fakePhone(overrides: Partial<FakePhone> = {}): FakePhone {
  const streams: FakePhone['streams'] = new Set()
  return {
    streams,
    announce: event => {
      const line = new TextEncoder().encode(`data: ${JSON.stringify(event)}\n\n`)
      streams.forEach(stream => stream.enqueue(line))
    },
    dropStreams: () => {
      streams.forEach(stream => stream.close())
      streams.clear()
    },
    messages: [makeMessage()],
    said: [],
    status: makeStatus(),
    token: 'secret-token',
    events: [],
    settings: makeSettings(),
    refuseSettings: null,
    clip: () => new Response('video-bytes', { headers: { 'Content-Length': '11' } }),
    ...overrides
  }
}

/**
 * A fetch mock for a whole home network: `phones` maps "host:port" to a phone. Addresses that are
 * not in it fail like a real unreachable address.
 */
export function fakeNetwork(phones: Record<string, FakePhone>) {
  const whep = whepFetchMock()
  const mock = vi.fn(async (input: string, init: RequestInit = {}): Promise<Response> => {
    const url = new URL(input)
    const phone = phones[url.host]
    if (init.signal?.aborted) throw new DOMException('Aborted', 'AbortError')
    if (!phone) throw new TypeError('Failed to fetch')
    const auth = (init.headers as Record<string, string>).Authorization
    if (auth !== `Bearer ${phone.token}`) return jsonResponse({ error: 'Unauthorized' }, 401)
    const path = url.pathname
    const body = typeof init.body === 'string' && init.body.startsWith('{') ? JSON.parse(init.body) : {}

    if (path.startsWith('/api/whep')) return whep(input, init)
    if (path === '/api/status') return jsonResponse(phone.status)
    if (path === '/api/events') {
      const from = Number(url.searchParams.get('from'))
      const to = Number(url.searchParams.get('to'))
      return jsonResponse(phone.events.filter(event => event.timestamp >= from && event.timestamp < to))
    }
    if (path === '/api/events/stream') {
      const { streams } = phone
      return new Response(
        new ReadableStream<Uint8Array>({
          start(controller) {
            streams.add(controller)
            init.signal?.addEventListener('abort', () => {
              if (streams.delete(controller)) controller.error(new DOMException('Aborted', 'AbortError'))
            })
          }
        })
      )
    }
    if (path === '/api/say') {
      phone.said.push(body.text)
      return jsonResponse({ said: body.text })
    }
    if (path === '/api/messages') {
      if (init.method !== 'POST') return jsonResponse(phone.messages)
      const message = makeMessage({ id: `m${phone.messages.length}`, name: body.text, text: body.text })
      phone.messages = [...phone.messages, message]
      return jsonResponse(message, 201)
    }
    const message = phone.messages.find(({ id }) => path.startsWith(`/api/messages/${id}`))
    if (message && init.method === 'DELETE') {
      phone.messages = phone.messages.filter(item => item !== message)
      return jsonResponse({ removed: true })
    }
    if (message && path.endsWith('/play')) {
      phone.said.push(message.id)
      return jsonResponse({ said: message.name })
    }
    if (path.endsWith('/audio')) return new Response('sound-bytes')
    if (path === '/api/settings') {
      if (init.method === 'POST') {
        if (phone.refuseSettings) return jsonResponse({ error: 'Invalid value' }, phone.refuseSettings)
        phone.settings = { ...phone.settings, ...body }
      }
      return jsonResponse(phone.settings)
    }
    if (path.endsWith('/snapshot')) return new Response('photo-bytes')
    if (path.endsWith('/video')) return phone.clip()
    if (path === '/api/flashlight') phone.status = { ...phone.status, flashlight: body.on }
    if (path === '/api/siren') phone.status = { ...phone.status, sirenActive: true }
    if (path === '/api/siren/stop') phone.status = { ...phone.status, sirenActive: false }
    if (path === '/api/recording') phone.status = { ...phone.status, paused: !body.on }
    if (path === '/api/camera') {
      const { focus: _focus, ...change } = body
      phone.status = { ...phone.status, ...change }
    }
    return jsonResponse(phone.status)
  })
  return Object.assign(mock, {
    /** Every request as "METHOD host:port/path", without the query. */
    requests: () =>
      mock.mock.calls.map(([input, init]) => {
        const url = new URL(input)
        return `${init?.method ?? 'GET'} ${url.host}${url.pathname}`
      })
  })
}

/** Counts object URLs, so a test can prove that every one is given back. */
export function trackObjectUrls() {
  const open = new Set<string>()
  let made = 0
  Object.assign(URL, {
    createObjectURL: () => {
      const url = `blob:test/${++made}`
      open.add(url)
      return url
    },
    revokeObjectURL: (url: string) => void open.delete(url)
  })
  return { open, made: () => made }
}

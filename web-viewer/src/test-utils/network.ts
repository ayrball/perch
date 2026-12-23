import { vi } from 'vitest'
import type { CameraSettings, PerchEvent, Status } from '../lib/api'
import { whepFetchMock } from './fakeRtc'
import { jsonResponse, makeSettings, makeStatus } from './fixtures'

/** One fake camera phone. Change its fields during a test to change what it answers. */
export interface FakePhone {
  status: Status
  token: string
  events: PerchEvent[]
  settings: CameraSettings
  /** Status code for POST /api/settings instead of saving. */
  refuseSettings: number | null
  clip: () => Response
}

export function fakePhone(overrides: Partial<FakePhone> = {}): FakePhone {
  return {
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

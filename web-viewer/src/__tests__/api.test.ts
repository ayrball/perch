import { describe, it, expect, vi } from 'vitest'
import {
  DOWNLOAD_STALL_MS,
  HttpError,
  NetworkError,
  PerchClient,
  REQUEST_TIMEOUT_MS,
  RateLimitedError,
  STREAM_SILENCE_MS,
  UnauthorizedError,
  eventReader,
  normalizeEvents,
  normalizeStatus
} from '../lib/api'
import { jsonResponse, makeEvent, makeStatus } from '../test-utils/fixtures'

function client() {
  return new PerchClient({ controlUrl: 'http://phone.local:8080/', token: 'secret-token' })
}

type FetchCall = [string, RequestInit]

function callsOf(fetchMock: ReturnType<typeof vi.fn>): FetchCall[] {
  return fetchMock.mock.calls as unknown as FetchCall[]
}

function headersOf(call: FetchCall): Record<string, string> {
  return call[1].headers as Record<string, string>
}

describe('PerchClient', () => {
  it('sends the bearer token and parses the status', async () => {
    const status = makeStatus()
    const fetchMock = vi.fn(async () => jsonResponse(status))
    vi.stubGlobal('fetch', fetchMock)

    await expect(client().getStatus()).resolves.toEqual(status)

    const [call] = callsOf(fetchMock)
    expect(call[0]).toBe('http://phone.local:8080/api/status')
    expect(headersOf(call).Authorization).toBe('Bearer secret-token')
    expect(call[1].method).toBe('GET')
  })

  it('loads every page of a long day, without gaps or doubles', async () => {
    // 1100 events, two per millisecond, so a page can end in the middle of a millisecond.
    const stored = Array.from({ length: 1100 }, (_, index) => makeEvent({ id: index + 1, timestamp: 5000 + Math.floor(index / 2) }))
    const fetchMock = vi.fn(async (url: string) => {
      const query = new URL(url).searchParams
      const [limit, from, to] = ['limit', 'from', 'to'].map(key => Number(query.get(key)))
      const rows = stored.filter(event => event.timestamp >= from && event.timestamp < to)
      return jsonResponse(rows.sort((a, b) => b.id - a.id).slice(0, limit))
    })
    vi.stubGlobal('fetch', fetchMock)

    const events = await client().getEvents(5000, 9000)

    expect(events.map(event => event.id)).toEqual(Array.from({ length: 1100 }, (_, index) => 1100 - index))
    expect(fetchMock.mock.calls[0][0]).toBe('http://phone.local:8080/api/events?limit=500&from=5000&to=9000')
    expect(fetchMock).toHaveBeenCalledTimes(3)
  })

  it('finds the current version of one event', async () => {
    const fetchMock = vi.fn(async () => jsonResponse([makeEvent({ id: 8, timestamp: 70 }), makeEvent({ id: 7, timestamp: 70 })]))
    vi.stubGlobal('fetch', fetchMock)

    expect((await client().getEvent(7, 70))?.id).toBe(7)
    expect(await client().getEvent(9, 70)).toBeNull()
    expect(callsOf(fetchMock)[0][0]).toContain('from=70&to=71')
  })

  it('never follows a redirect with the token', async () => {
    const fetchMock = vi.fn(async () => jsonResponse(makeStatus()))
    vi.stubGlobal('fetch', fetchMock)
    await client().getStatus()
    expect(callsOf(fetchMock)[0][1].redirect).toBe('error')
  })

  it('posts JSON bodies for control commands, always with the token', async () => {
    const fetchMock = vi.fn(async () => jsonResponse(makeStatus()))
    vi.stubGlobal('fetch', fetchMock)
    const api = client()

    await api.setFlashlight(true)
    await api.startSiren(10)
    await api.stopSiren()
    await api.flipCamera()
    await api.changeSettings({ videoQuality: '720p' })

    const calls = callsOf(fetchMock)
    expect(calls.map(([url]) => url.replace('http://phone.local:8080', ''))).toEqual([
      '/api/flashlight',
      '/api/siren',
      '/api/siren/stop',
      '/api/camera/flip',
      '/api/settings'
    ])
    expect(calls.map(([, init]) => init.method)).toEqual(['POST', 'POST', 'POST', 'POST', 'POST'])
    expect(calls[0][1].body).toBe('{"on":true}')
    expect(calls[1][1].body).toBe('{"seconds":10}')
    expect(calls[2][1].body).toBeUndefined()
    expect(calls[4][1].body).toBe('{"videoQuality":"720p"}')
    expect(headersOf(calls[0])['Content-Type']).toBe('application/json')
    expect(headersOf(calls[2])['Content-Type']).toBeUndefined()
    for (const call of calls) {
      expect(headersOf(call).Authorization).toBe('Bearer secret-token')
    }
  })

  it('maps 401 to UnauthorizedError', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse({ error: 'bad token' }, 401)))

    await expect(client().getStatus()).rejects.toBeInstanceOf(UnauthorizedError)
  })

  it('maps other failures to HttpError using the error message from the phone', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse({ error: 'Camera busy' }, 409)))

    const error = await client().flipCamera().catch((e: unknown) => e)

    expect(error).toBeInstanceOf(HttpError)
    expect((error as HttpError).status).toBe(409)
    expect((error as HttpError).message).toBe('Camera busy')
  })

  it('falls back to a generic message when the error body is not JSON', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('oops', { status: 500 })))

    await expect(client().getStatus()).rejects.toThrow('The camera answered with an error (500).')
  })

  it('maps fetch failures to NetworkError', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => Promise.reject(new TypeError('Failed to fetch'))))

    await expect(client().getStatus()).rejects.toBeInstanceOf(NetworkError)
  })

  it('aborts and reports a NetworkError after the timeout', async () => {
    vi.useFakeTimers()
    vi.stubGlobal(
      'fetch',
      vi.fn(
        (_url: string, init: RequestInit) =>
          new Promise((_resolve, reject) => {
            init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')))
          })
      )
    )

    const outcome = client().getStatus().catch((e: unknown) => e)
    await vi.advanceTimersByTimeAsync(REQUEST_TIMEOUT_MS + 1)

    const error = await outcome
    expect(error).toBeInstanceOf(NetworkError)
    expect((error as NetworkError).message).toMatch(/did not answer in time/)
  })

  it('maps 429 to RateLimitedError with a clear message', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse({ error: 'locked' }, 429)))

    const error = await client().getStatus().catch((e: unknown) => e)

    expect(error).toBeInstanceOf(RateLimitedError)
    expect(error).toBeInstanceOf(HttpError)
    expect((error as RateLimitedError).status).toBe(429)
    expect((error as RateLimitedError).message).toMatch(/wait a minute/i)
  })

  it('keeps the timeout armed while the response body is being read', async () => {
    vi.useFakeTimers()
    vi.stubGlobal(
      'fetch',
      vi.fn(async (_url: string, init: RequestInit) => {
        // Headers arrive immediately, but the body never finishes until the request is aborted.
        const stalled = new Promise<unknown>((_resolve, reject) => {
          init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')))
        })
        return { status: 200, ok: true, json: () => stalled } as unknown as Response
      })
    )

    const outcome = client().getStatus().catch((e: unknown) => e)
    await vi.advanceTimersByTimeAsync(REQUEST_TIMEOUT_MS + 1)

    const error = await outcome
    expect(error).toBeInstanceOf(NetworkError)
    expect((error as NetworkError).message).toMatch(/did not answer in time/)
  })

  it('does not leave a timer running after a successful request', async () => {
    vi.useFakeTimers()
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse(makeStatus())))

    await client().getStatus()

    expect(vi.getTimerCount()).toBe(0)
  })

  it('reports an unparsable body as an HttpError', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('<html>', { status: 200 })))

    await expect(client().getStatus()).rejects.toBeInstanceOf(HttpError)
  })

  it('reports a non-object status as an HttpError', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse('nope')))

    await expect(client().getStatus()).rejects.toBeInstanceOf(HttpError)
  })
})

describe('getClip', () => {
  const clip = (chunks: string[], headers: Record<string, string> = {}, close = true) =>
    new Response(
      new ReadableStream({
        start(controller) {
          chunks.forEach(chunk => controller.enqueue(new TextEncoder().encode(chunk)))
          if (close) controller.close()
        }
      }),
      { status: 200, headers }
    )

  it('reports an already cancelled clip as AbortError without sending a request', async () => {
    const send = vi.fn()
    vi.stubGlobal('fetch', send)
    const abort = new AbortController()
    abort.abort()
    await expect(client().getClip(12, abort.signal)).rejects.toMatchObject({ name: 'AbortError' })
    expect(send).not.toHaveBeenCalled()
  })

  it('reports progress and returns the whole clip as video', async () => {
    const fetchMock = vi.fn(async () => clip(['abc', 'de'], { 'Content-Length': '5' }))
    vi.stubGlobal('fetch', fetchMock)
    const progress = vi.fn()

    const blob = await client().getClip(12, new AbortController().signal, progress)

    expect(blob.type).toBe('video/mp4')
    expect(blob.size).toBe(5)
    expect(progress.mock.calls).toEqual([
      [3, 5],
      [5, 5]
    ])
    expect(callsOf(fetchMock)[0][0]).toBe('http://phone.local:8080/api/clips/12/video')
    expect(headersOf(callsOf(fetchMock)[0]).Authorization).toBe('Bearer secret-token')
  })

  it('refuses a clip that stopped early', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => clip(['abc'], { 'Content-Length': '5' })))
    await expect(client().getClip(12, new AbortController().signal)).rejects.toThrow('The download stopped early.')
  })

  it('gives up only when nothing arrives any more', async () => {
    vi.useFakeTimers()
    vi.stubGlobal(
      'fetch',
      vi.fn(async (_url: string, init: RequestInit) => {
        const response = clip(['abc'], {}, false)
        const reader = response.body!.getReader()
        const read = () =>
          Promise.race([
            reader.read(),
            new Promise<never>((_resolve, reject) => init.signal?.addEventListener('abort', () => reject(new Error('aborted'))))
          ])
        return { ok: true, status: 200, headers: new Headers(), body: { getReader: () => ({ read }) } } as unknown as Response
      })
    )
    const settled = vi.fn()
    const outcome = client().getClip(12, new AbortController().signal).catch(settled)

    await vi.advanceTimersByTimeAsync(DOWNLOAD_STALL_MS - 1)
    expect(settled).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(2)
    await outcome
    expect(settled.mock.calls[0][0]).toBeInstanceOf(NetworkError)
  })
})

describe('messages', () => {
  it('stores, plays, deletes and says, without reading the answer as a status', async () => {
    const fetchMock = vi.fn(async () => jsonResponse({ said: 'x' }))
    vi.stubGlobal('fetch', fetchMock)
    const api = client()
    await api.addMessage('Hi')
    await api.playMessage('a/b')
    await api.deleteMessage('a')
    await api.say('Hello')
    expect(callsOf(fetchMock).map(([url, init]) => `${init.method} ${new URL(url).pathname} ${init.body ?? ''}`.trim())).toEqual([
      'POST /api/messages {"text":"Hi"}',
      'POST /api/messages/a%2Fb/play',
      'DELETE /api/messages/a',
      'POST /api/say {"text":"Hello"}'
    ])
  })
})

describe('event stream', () => {
  const line = (id: number) => `data: ${JSON.stringify(makeEvent({ id, timestamp: 5, title: 'Tür' }))}\n\n`

  it('reads events from pieces that end anywhere', () => {
    const read = eventReader()
    const text = `:\n\n${line(1)}data: broken\n\n${line(2).replace(/\n/g, '\r\n')}`
    const events = [...text].flatMap(char => read(char))
    expect(events.map(event => event.id)).toEqual([1, 2])
  })

  function openStream() {
    let push!: ReadableStreamDefaultController<Uint8Array>
    const fetchMock = vi.fn(async () => new Response(new ReadableStream<Uint8Array>({ start: controller => void (push = controller) })))
    vi.stubGlobal('fetch', fetchMock)
    const events: string[] = []
    const opened = vi.fn()
    const abort = new AbortController()
    const ended = client().streamEvents(abort.signal, opened, event => events.push(`${event.id} ${event.title}`)).catch(error => error)
    return { fetchMock, events, opened, abort, ended, push: () => push }
  }

  it('sends the token, keeps letters whole and rejects when the camera ends it', async () => {
    const { fetchMock, events, opened, ended, push } = openStream()
    await vi.waitFor(() => expect(opened).toHaveBeenCalledTimes(1))
    expect(headersOf(callsOf(fetchMock)[0]).Authorization).toBe('Bearer secret-token')
    const bytes = new TextEncoder().encode(line(3))
    const middle = bytes.indexOf(0xc3) + 1
    push().enqueue(bytes.slice(0, middle))
    push().enqueue(bytes.slice(middle))
    push().close()
    expect(await ended).toBeInstanceOf(NetworkError)
    expect(events).toEqual(['3 Tür'])
  })

  it('outlives a normal request, but not a silent camera', async () => {
    vi.useFakeTimers()
    const { ended, opened } = openStream()
    const done = vi.fn()
    void ended.then(done)
    await vi.advanceTimersByTimeAsync(STREAM_SILENCE_MS - 1)
    expect(opened).toHaveBeenCalled()
    expect(callsOf(vi.mocked(fetch) as never)[0][1].signal?.aborted).toBe(false)
    await vi.advanceTimersByTimeAsync(2)
    expect(callsOf(vi.mocked(fetch) as never)[0][1].signal?.aborted).toBe(true)
  })
})

describe('normalizeStatus', () => {
  it.each([-1, 1.5, '2', true, null, Infinity, NaN, Number.MAX_SAFE_INTEGER + 1])(
    'ignores an invalid automatic restart count of %s',
    autoRestarts => {
      expect(normalizeStatus({ autoRestarts }).autoRestarts).toBeUndefined()
    }
  )

  it('keeps zero and null and drops unknown restart reasons', () => {
    expect(normalizeStatus({ autoRestarts: 0, lastAutoRestart: null }))
      .toMatchObject({ autoRestarts: 0, lastAutoRestart: null })
    expect(normalizeStatus({ autoRestarts: 2, lastAutoRestart: 'future_code' }))
      .toMatchObject({ autoRestarts: 2, lastAutoRestart: null })
  })

  it('passes a complete status through unchanged', () => {
    const status = makeStatus()

    expect(normalizeStatus(JSON.parse(JSON.stringify(status)))).toEqual(status)
  })

  it('survives missing sections and null fields instead of throwing', () => {
    const status = normalizeStatus({ deviceName: 'Cam', battery: { percent: 50, temperatureC: null } })

    expect(status.deviceName).toBe('Cam')
    expect(status.objects).toEqual([])
    expect(status.supportedQualities).toEqual([])
    expect(status.limits).toEqual({ minZoom: 1, maxZoom: 1, minExposure: 0, maxExposure: 0, light: false })
    expect([status.canHear, status.paused, status.zoom]).toEqual([false, false, 1])
    expect(status.backup).toBeNull()
    expect(status.storage).toBeNull()
    expect(status.battery).toEqual({ percent: 50, charging: false, temperatureC: null })
    expect(status.camera).toBe('back')
    expect(status.videoQuality).toBe('1080p')
  })

  it('drops malformed objects and counts the people in the list when the number is missing', () => {
    const box = { x: 0.1, y: 0.2, w: 0.3, h: 0.4 }
    const status = normalizeStatus({
      objects: [{ kind: 'person', ...box }, { kind: 'pet', ...box }, { kind: 'ghost', ...box }, box, { kind: 'pet', x: 'a' }, null, 7]
    })

    expect(status.objects).toEqual([{ kind: 'person', ...box }, { kind: 'pet', ...box }])
    expect(status.people).toBe(1)
  })

  it('knows every quality, in order, and leaves out unknown ones', () => {
    expect(normalizeStatus({ supportedQualities: ['4K', '8K', '1440p'] }).supportedQualities).toEqual(['1440p', '4K'])
  })

  it('rejects unknown enum values and non-finite numbers', () => {
    const status = normalizeStatus({
      camera: 'sideways',
      videoQuality: '8K',
      recordingSeconds: Number.NaN,
      backup: { state: 'weird', quotaUsedBytes: 'lots', quotaTotalBytes: null }
    })

    expect(status.camera).toBe('back')
    expect(status.videoQuality).toBe('1080p')
    expect(status.recordingSeconds).toBe(0)
    expect(status.backup).toMatchObject({ state: 'disconnected', quotaUsedBytes: null, quotaTotalBytes: null })
  })

  it('keeps an unlimited quota (null total with known usage) intact', () => {
    const status = normalizeStatus({ backup: { state: 'connected', quotaUsedBytes: 123, quotaTotalBytes: null } })

    expect(status.backup).toMatchObject({ quotaUsedBytes: 123, quotaTotalBytes: null })
  })

  it('keeps only text in the list of addresses', () => {
    expect(normalizeStatus({ hosts: ['10.0.0.1', 5, null] }).hosts).toEqual(['10.0.0.1'])
    expect(normalizeStatus({ hosts: 'nope' }).hosts).toEqual([])
  })

  it('throws for a payload that is not an object', () => {
    expect(() => normalizeStatus(null)).toThrow()
    expect(() => normalizeStatus([])).toThrow()
  })
})

describe('normalizeEvents', () => {
  it('drops entries that cannot be displayed and fills defaults for the rest', () => {
    const events = normalizeEvents([
      { id: 1, type: 'MOTION', timestamp: 5, title: 'Motion' },
      { id: 'x', type: 'MOTION', timestamp: 5 },
      { id: 2, type: 'MOTION' },
      null
    ])

    expect(events).toEqual([
      makeEvent({ id: 1, title: 'Motion', description: '', timestamp: 5 })
    ])
  })

  it('treats an unknown clip state, or a ready clip without an id, as no clip', () => {
    const base = { id: 1, type: 'MOTION', timestamp: 5 }
    const states = normalizeEvents([
      { ...base, clipState: 'ready', clipId: 4 },
      { ...base, clipState: 'ready', clipId: null },
      { ...base, clipState: 'teleported' }
    ]).map(event => event.clipState)
    expect(states).toEqual(['ready', 'none', 'none'])
  })

  it('throws when the payload is not a list', () => {
    expect(() => normalizeEvents({})).toThrow()
  })
})

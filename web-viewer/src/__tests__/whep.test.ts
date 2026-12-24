import { describe, it, expect, vi } from 'vitest'
import {
  WhepError,
  backoffDelay,
  waitForIceGathering,
  whepConnect,
  whepDisconnect
} from '../lib/whep'
import { FakePeerConnection, asPeerConnection, whepFetchMock } from '../test-utils/fakeRtc'

const WHEP_URL = 'http://192.168.1.100:8080/api/whep'
const TOKEN = 'secret:token'

describe('whepConnect', () => {
  it('POSTs the SDP offer and applies the answer', async () => {
    const fetchMock = whepFetchMock({ location: '/api/whep/session-1' })
    vi.stubGlobal('fetch', fetchMock)
    const pc = new FakePeerConnection()

    const session = await whepConnect(asPeerConnection(pc), WHEP_URL, TOKEN)

    expect(pc.transceivers).toEqual([{ kind: 'video', direction: 'recvonly' }])
    const [url, init] = fetchMock.mock.calls[0]
    expect(url).toBe(WHEP_URL)
    expect(init?.method).toBe('POST')
    expect((init?.headers as Record<string, string>)['Content-Type']).toBe('application/sdp')
    expect((init?.headers as Record<string, string>).Authorization).toBe('Bearer secret:token')
    expect(init?.redirect).toBe('error')
    expect(init?.body).toBe('v=0 offer-sdp')
    expect(pc.remoteDescription).toEqual({ type: 'answer', sdp: 'v=0 answer-sdp' })
    expect(session.resourceUrl).toBe('http://192.168.1.100:8080/api/whep/session-1')
  })

  it('offers only sound, both ways, on a connection of its own', async () => {
    vi.stubGlobal('fetch', whepFetchMock())
    const pc = new FakePeerConnection()
    const session = await whepConnect(asPeerConnection(pc), WHEP_URL, TOKEN, { media: 'sound' })
    expect(pc.transceivers).toEqual([{ kind: 'audio', direction: 'sendrecv' }])
    expect(session.sender).not.toBeNull()

    vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 503 })))
    await expect(
      whepConnect(asPeerConnection(new FakePeerConnection()), WHEP_URL, TOKEN, { media: 'sound' })
    ).rejects.toThrow('Two people already listen or talk to this camera.')
  })

  it('ignores a session address outside this camera, because the DELETE carries the token', async () => {
    for (const location of ['http://other:8080/api/whep/1', '//other/api/whep/1', '/api/siren', 'http://192.168.1.100:9/api/whep/1']) {
      vi.stubGlobal('fetch', whepFetchMock({ location }))
      const session = await whepConnect(asPeerConnection(new FakePeerConnection()), WHEP_URL, TOKEN)
      expect(session.resourceUrl).toBeNull()
    }
  })

  it('tolerates a missing Location', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('answer', { status: 201 })))
    const session = await whepConnect(asPeerConnection(new FakePeerConnection()), WHEP_URL, TOKEN)
    expect(session.resourceUrl).toBeNull()
  })

  it('says why the camera refused', async () => {
    for (const [status, message] of [
      [401, 'The camera refused the saved code.'],
      [503, 'Too many people are watching this camera.'],
      [404, 'The camera answered with an error (404).']
    ] as const) {
      vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status })))
      await expect(whepConnect(asPeerConnection(new FakePeerConnection()), WHEP_URL, TOKEN)).rejects.toThrow(message)
    }
  })

  it('treats an unparsable Location as no session resource instead of throwing', async () => {
    vi.stubGlobal('fetch', whepFetchMock({ location: 'http://[bad' }))
    const pc = new FakePeerConnection()

    const session = await whepConnect(asPeerConnection(pc), WHEP_URL, TOKEN)

    expect(session.resourceUrl).toBeNull()
    expect(pc.remoteDescription).toEqual({ type: 'answer', sdp: 'v=0 answer-sdp' })
  })

  it('fails with a WhepError when the server is unreachable', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => Promise.reject(new TypeError('Failed to fetch'))))

    await expect(
      whepConnect(asPeerConnection(new FakePeerConnection()), WHEP_URL, TOKEN)
    ).rejects.toBeInstanceOf(WhepError)
  })

  it('releases the server session when the answer cannot be applied', async () => {
    const fetchMock = whepFetchMock({ location: '/api/whep/session-9' })
    vi.stubGlobal('fetch', fetchMock)
    const pc = new FakePeerConnection()
    pc.setRemoteDescription = async () => {
      throw new Error('bad sdp')
    }

    await expect(whepConnect(asPeerConnection(pc), WHEP_URL, TOKEN)).rejects.toBeInstanceOf(WhepError)

    const deleteCall = fetchMock.mock.calls.find(([, init]) => init?.method === 'DELETE')
    expect(deleteCall?.[0]).toBe('http://192.168.1.100:8080/api/whep/session-9')
  })
})

describe('whepDisconnect', () => {
  it('sends DELETE to the session resource and never throws', async () => {
    const fetchMock = whepFetchMock()
    vi.stubGlobal('fetch', fetchMock)

    await whepDisconnect('http://192.168.1.100:8080/api/whep/session-1', TOKEN)

    expect(fetchMock).toHaveBeenCalledWith(
      'http://192.168.1.100:8080/api/whep/session-1',
      expect.objectContaining({ method: 'DELETE', headers: { Authorization: 'Bearer secret:token' } })
    )

    vi.stubGlobal('fetch', vi.fn(async () => Promise.reject(new Error('offline'))))
    await expect(whepDisconnect('http://x/y', TOKEN)).resolves.toBeUndefined()
  })
})

describe('waitForIceGathering', () => {
  it('resolves immediately when gathering is complete', async () => {
    const pc = new FakePeerConnection()
    await expect(waitForIceGathering(asPeerConnection(pc), { timeoutMs: 2000 })).resolves.toBeUndefined()
  })

  it('resolves when gathering completes', async () => {
    const pc = new FakePeerConnection()
    pc.iceGatheringState = 'gathering'
    const done = vi.fn()
    const waiting = waitForIceGathering(asPeerConnection(pc), { timeoutMs: 2000 }).then(done)

    await Promise.resolve()
    expect(done).not.toHaveBeenCalled()
    pc.iceGatheringState = 'complete'
    pc.dispatchEvent(new Event('icegatheringstatechange'))
    await waiting

    expect(done).toHaveBeenCalled()
  })

  it('gives up after the timeout', async () => {
    vi.useFakeTimers()
    const pc = new FakePeerConnection()
    pc.iceGatheringState = 'gathering'
    const done = vi.fn()
    void waitForIceGathering(asPeerConnection(pc), { timeoutMs: 2000 }).then(done)

    await vi.advanceTimersByTimeAsync(1999)
    expect(done).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(2)
    expect(done).toHaveBeenCalled()
  })
})

describe('backoffDelay', () => {
  it('doubles from 1s up to 15s', () => {
    expect([0, 1, 2, 3, 4, 5, 10].map(backoffDelay)).toEqual([1000, 2000, 4000, 8000, 15000, 15000, 15000])
  })
})

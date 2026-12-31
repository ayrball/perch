import { describe, it, expect, vi, beforeEach } from 'vitest'
import { CameraLink, REFUSED_PAUSE_MS, SEARCH_TIMEOUT_MS, STATUS_POLL_MS, type LinkState } from '../lib/cameraLink'
import type { Camera } from '../lib/cameras'
import { jsonResponse, makeCamera, makeStatus } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone, type FakePhone } from '../test-utils/network'

const HOME = '192.168.1.50:8080'
const AWAY = '100.101.1.2:8080'

function setUp(phones: Record<string, FakePhone>, camera = makeCamera({ hosts: ['192.168.1.50', '100.101.1.2'] })) {
  const network = fakeNetwork(phones)
  vi.stubGlobal('fetch', network)
  const states: LinkState[] = []
  const learned: Camera[] = []
  const link = new CameraLink(camera, state => states.push(state), updated => learned.push(updated))
  const hosts = () => [...new Set(network.requests().map(request => request.split(' ')[1].split('/')[0]))]
  return { network, link, states, learned, hosts, connections: () => states.map(state => state.connection) }
}

const wait = (ms = 0) => vi.advanceTimersByTimeAsync(ms)

beforeEach(() => {
  vi.useFakeTimers()
})

describe('finding the camera', () => {
  it('asks every address at once, uses the one that answers, and stays with it', async () => {
    const { network, link } = setUp({ [AWAY]: fakePhone() })

    link.start()
    expect(network.requests()).toEqual([`GET ${HOME}/api/status`, `GET ${AWAY}/api/status`])
    await wait()
    expect(link.state).toMatchObject({ connection: 'online', whepUrl: `http://${AWAY}/api/whep` })

    network.mockClear()
    await wait(STATUS_POLL_MS * 3)
    expect(network.requests()).toEqual(Array(3).fill(`GET ${AWAY}/api/status`))
    link.stop()
  })

  it('does not accept a different camera on a saved address', async () => {
    const stranger = fakePhone({ status: makeStatus({ cameraId: 'cam-2' }) })
    const phones: Record<string, FakePhone> = { [HOME]: stranger }
    const { link } = setUp(phones)

    link.start()
    await wait()
    expect(link.state).toMatchObject({ connection: 'offline', client: null, whepUrl: null })

    phones[AWAY] = fakePhone()
    await wait(1000)
    expect(link.state.whepUrl).toBe(`http://${AWAY}/api/whep`)
    link.stop()
  })

  it('leaves an address when another camera takes it over', async () => {
    const phones = { [HOME]: fakePhone() }
    const { link, states } = setUp(phones)
    link.start()
    await wait()

    phones[HOME].status = makeStatus({ cameraId: 'cam-2', people: 1 })
    await wait(STATUS_POLL_MS)

    expect(link.state.connection).toBe('offline')
    expect(states.some(state => state.status?.cameraId === 'cam-2')).toBe(false)
    link.stop()
  })

  it('gives up on a silent address after three seconds', async () => {
    const { link } = setUp({})
    vi.stubGlobal(
      'fetch',
      vi.fn(
        (_url: string, init: RequestInit) =>
          new Promise((_resolve, reject) => init.signal?.addEventListener('abort', () => reject(new Error('aborted'))))
      )
    )
    link.start()
    await wait(SEARCH_TIMEOUT_MS - 1)
    expect(link.state.connection).toBe('connecting')
    await wait(1)
    expect(link.state.connection).toBe('offline')
    link.stop()
  })

  it('searches again with growing pauses', async () => {
    const { network, link } = setUp({}, makeCamera())
    link.start()
    const seen: number[] = []
    for (let second = 0; second < 32; second++) {
      await wait(second === 0 ? 0 : 1000)
      if (network.mock.calls.length > seen.length) seen.push(second)
    }
    expect(seen).toEqual([0, 1, 3, 7, 15, 30])
    link.stop()
  })
})

describe('losing the camera', () => {
  it('survives one lost request without blanking anything', async () => {
    const phones: Record<string, FakePhone> = { [HOME]: fakePhone() }
    const { link, connections } = setUp(phones)
    link.start()
    await wait()
    const phone = phones[HOME]
    delete phones[HOME]
    await wait(STATUS_POLL_MS)
    phones[HOME] = phone
    await wait(STATUS_POLL_MS)

    expect(new Set(connections())).toEqual(new Set(['online']))
    link.stop()
  })

  it('moves to another address after two lost requests', async () => {
    const phones: Record<string, FakePhone> = { [HOME]: fakePhone({ status: makeStatus({ hosts: ['192.168.1.50', '100.101.1.2'] }) }) }
    const { link } = setUp(phones)
    link.start()
    await wait()
    phones[AWAY] = phones[HOME]
    delete phones[HOME]
    await wait(STATUS_POLL_MS * 2)

    expect(link.state).toMatchObject({ connection: 'online', whepUrl: `http://${AWAY}/api/whep` })
    link.stop()
  })

  it('forgets the old status while offline', async () => {
    const phones: Record<string, FakePhone> = { [HOME]: fakePhone({ status: makeStatus({ people: 1 }) }) }
    const { link } = setUp(phones)
    link.start()
    await wait()
    delete phones[HOME]
    await wait(STATUS_POLL_MS * 2)
    expect(link.state).toEqual({ connection: 'offline', status: null, client: null, whepUrl: null, tunnel: null })
    link.stop()
  })

  it('tries a refused code only once a minute, so the phone does not lock this browser out', async () => {
    const { network, link } = setUp({ [HOME]: fakePhone({ token: 'a-new-token' }) }, makeCamera())
    link.start()
    await wait()
    expect(link.state.connection).toBe('unauthorized')
    await wait(REFUSED_PAUSE_MS - 1)
    expect(network).toHaveBeenCalledTimes(1)
    await wait(1)
    expect(network).toHaveBeenCalledTimes(2)
    link.stop()
  })

  it('still finds the camera when another phone refuses the code', async () => {
    const { link } = setUp({ [HOME]: fakePhone({ token: 'somebody-else' }), [AWAY]: fakePhone() })
    link.start()
    await wait()
    expect(link.state).toMatchObject({ connection: 'online', whepUrl: `http://${AWAY}/api/whep` })
    link.stop()
  })

  it('waits a minute after too many attempts', async () => {
    const { link } = setUp({}, makeCamera())
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse({ error: 'locked' }, 429)))
    link.start()
    await wait()
    expect(link.state.connection).toBe('rate_limited')
    link.stop()
  })
})

describe('the token', () => {
  it('only ever goes to the addresses of its own camera', async () => {
    const reported = fakePhone({ status: makeStatus({ hosts: ['192.168.1.50', 'evil.com/x', 'user@evil.com'] }) })
    const phones: Record<string, FakePhone> = { [HOME]: reported, 'evil.com': fakePhone(), [AWAY]: fakePhone() }
    const { link, hosts, learned } = setUp(phones, makeCamera())
    link.start()
    await wait(STATUS_POLL_MS * 2)
    delete phones[HOME]
    await wait(60_000)

    expect(hosts()).toEqual([HOME])
    expect(learned).toEqual([])
    link.stop()
  })

  it('stops going to an address that a new code no longer lists', async () => {
    const phones = { [HOME]: fakePhone(), [AWAY]: fakePhone({ status: makeStatus({ hosts: ['100.101.1.2'] }) }) }
    const { network, link } = setUp(phones, makeCamera())
    link.start()
    await wait()

    network.mockClear()
    link.update(makeCamera({ hosts: ['100.101.1.2'] }))
    expect(link.state.client).toBeNull()
    await wait(STATUS_POLL_MS * 3)

    expect(network.requests().every(request => request.includes(AWAY))).toBe(true)
    expect(link.state.connection).toBe('online')
    link.stop()
  })

  it('sends nothing after the camera was removed', async () => {
    const { network, link } = setUp({ [HOME]: fakePhone() })
    link.start()
    await wait()
    link.stop()
    network.mockClear()
    await wait(60_000)
    expect(network).not.toHaveBeenCalled()
  })
})

describe('what the camera reports', () => {
  it('updates the saved name and addresses once', async () => {
    const status = makeStatus({ cameraName: 'Back door', hosts: ['192.168.1.50', '10.0.0.4'] })
    const { link, learned } = setUp({ [HOME]: fakePhone({ status }) })
    link.start()
    await wait(STATUS_POLL_MS * 3)
    expect(learned).toEqual([makeCamera({ name: 'Back door', hosts: ['192.168.1.50', '10.0.0.4'] })])
    link.stop()
  })

  it('does not let an older poll overwrite the result of a command', async () => {
    const { network, link } = setUp({ [HOME]: fakePhone() }, makeCamera())
    link.start()
    await wait()
    let answer: (response: Response) => void = () => {}
    network.mockImplementationOnce(() => new Promise(resolve => (answer = resolve)))
    await wait(STATUS_POLL_MS)

    link.applyStatus(link.state.client!, makeStatus({ flashlight: true }))
    answer(jsonResponse(makeStatus({ flashlight: false })))
    await wait()

    expect(link.state.status?.flashlight).toBe(true)
    link.stop()
  })
})

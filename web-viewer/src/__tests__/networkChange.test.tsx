import { act, fireEvent, render, renderHook, screen } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import { LiveVideo } from '../components/LiveVideo'
import { CameraSettings } from '../components/CameraSettings'
import { SLIDER_PAUSE_MS } from '../components/fields'
import { useAdjust } from '../hooks/useAdjust'
import { useCameraLinks, type LinkedCamera } from '../hooks/useCameraLinks'
import { useCommands } from '../hooks/useCommands'
import { useDayEvents } from '../hooks/useDayEvents'
import { useEventStreams } from '../hooks/useEventStreams'
import { useSettings } from '../hooks/useSettings'
import { REQUEST_TIMEOUT_MS } from '../lib/api'
import { canSeal, newChallenge } from '../lib/awayKeys'
import { HOME_FIRST_MS } from '../lib/cameraLink'
import * as tunnels from '../lib/tunnel'
import { whepConnect, whepDisconnect } from '../lib/whep'
import { asPeerConnection, FakePeerConnection, installFakeRtc, whepFetchMock } from '../test-utils/fakeRtc'
import { jsonResponse, makeCamera, makeStatus } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone } from '../test-utils/network'

// Test the order of requests without waiting for native cryptography or real time.
vi.mock('../lib/awayKeys', () => ({
  canSeal: vi.fn(),
  newChallenge: vi.fn(),
  awayKeys: async () => ({ proof: async (challenge: string) => challenge.repeat(2) }),
}))

const host = '192.168.1.50:8080'
const wait = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const change = (type: 'offline' | 'online') => window.dispatchEvent(new Event(type))
const visible = () => document.dispatchEvent(new Event('visibilitychange'))
const open = (camera = makeCamera()) =>
  renderHook(cameras => useCameraLinks(cameras, () => {})[0], { initialProps: [camera] })
const proof = async (url: string) => {
  const challenge = new URL(url).searchParams.get('challenge')!
  return jsonResponse({ cameraId: 'cam-1', proof: challenge.repeat(2) })
}

let network: ReturnType<typeof fakeNetwork>

beforeEach(() => {
  vi.useFakeTimers()
  installFakeRtc()
  vi.mocked(canSeal).mockReturnValue(true)
  let nonce = 0
  vi.mocked(newChallenge).mockImplementation(() => (++nonce).toString(16).padStart(32, '0'))
  network = fakeNetwork({ [host]: fakePhone() })
  vi.stubGlobal('fetch', network)
})

it('removes request listeners and aborts pending WHEP without AbortSignal.any', async () => {
  vi.stubGlobal('AbortSignal', new Proxy(AbortSignal, {
    get: (target, key) => key === 'any' ? undefined : Reflect.get(target, key),
  }))
  const { result } = open()
  await wait()
  const { client, whepUrl, camera } = result.current
  const networkSignal = client!.networkSignal!
  const add = vi.spyOn(networkSignal, 'addEventListener')
  const remove = vi.spyOn(networkSignal, 'removeEventListener')
  await client!.getSettings()
  expect(add).toHaveBeenCalledTimes(1)
  expect(remove).toHaveBeenCalledWith('abort', add.mock.calls[0][1])

  const send = whepFetchMock({ hold: true })
  vi.stubGlobal('fetch', send)
  const connect = () => whepConnect(asPeerConnection(new FakePeerConnection()), whepUrl!, camera.token, {
    signal: new AbortController().signal, networkSignal,
  })
  const pending = expect(connect()).rejects.toThrow()
  await wait()
  act(() => { change('offline') })
  await pending
  expect(send.mock.calls[0][1]?.signal?.aborted).toBe(true)
  expect(remove).toHaveBeenCalledWith('abort', add.mock.calls[1][1])
  await expect(connect()).rejects.toThrow()
  await whepDisconnect(whepUrl! + '/1', camera.token, null, networkSignal)
  expect(send).toHaveBeenCalledTimes(1)
})

it('revokes a hidden client immediately, aborts requests and never wakes it while offline', async () => {
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false)
  const { result } = open()
  await wait()
  const client = result.current.client!
  network.mockClear()
  network.mockImplementation((_url, init) => new Promise((_resolve, reject) => {
    init?.signal?.addEventListener('abort', () => reject(new Error('aborted')))
  }))
  const pending = Promise.allSettled([
    client.setFlashlight(true),
    client.getClip(1, new AbortController().signal),
    client.streamEvents(new AbortController().signal, vi.fn(), vi.fn()),
  ])
  act(() => {
    visible() // starts a poll
    hidden.mockReturnValue(true)
    change('offline')
    expect(network).toHaveBeenCalledTimes(4)
    for (const [, init] of network.mock.calls) expect(init?.signal?.aborted).toBe(true)
  })
  expect((await pending).every(answer => answer.status === 'rejected')).toBe(true)
  expect(result.current).toMatchObject({ client: null, status: null, whepUrl: null })
  network.mockClear()
  hidden.mockReturnValue(false)
  act(() => { visible() })
  await wait(60_000)
  await expect(client.startSiren(10)).rejects.toThrow()
  expect(network).not.toHaveBeenCalled()
})

it('requires fresh home-only proof after online alone, even hidden, and rejects a late old proof', async () => {
  const { result } = open()
  await wait()
  const old = result.current.client!
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
  network.mockClear()
  act(() => { change('online') })
  await expect(old.flipCamera()).rejects.toThrow()
  expect(network).not.toHaveBeenCalled()

  let finish!: (response: Response) => void
  network.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  hidden.mockReturnValue(false)
  act(() => { visible() })
  const [first, init] = network.mock.calls[0]
  network.mockResolvedValueOnce(jsonResponse({ cameraId: 'cam-1', proof: 'f'.repeat(64) }))
  act(() => { change('online') })
  expect(init?.signal?.aborted).toBe(true)
  finish(jsonResponse({ cameraId: 'cam-1', proof: new URL(first).searchParams.get('challenge')!.repeat(2) }))
  await wait()
  expect(result.current.client).toBeNull()
  expect(network.requests()).toEqual(Array(2).fill(`GET ${host}/api/hello`))
  expect(network.mock.calls[1][0]).not.toBe(first)
  expect(JSON.stringify(network.mock.calls)).not.toContain(makeCamera().token)
})

it('replaces event, day and video connections when React sees only the new client at the same URL', async () => {
  const { result } = open()
  await wait()
  const old = result.current.client!
  function Feeds({ link }: { link: LinkedCamera }) {
    useEventStreams([link], true, { onEvent: vi.fn(), onReconnect: vi.fn() })
    useDayEvents([link], { from: 0, to: 100 }, true)
    return <LiveVideo link={link} fit="contain" />
  }
  const view = render(<Feeds link={result.current} />)
  await wait()
  const pc = FakePeerConnection.instances[0]
  network.mockClear()
  network.mockImplementationOnce(proof)
  act(() => {
    change('offline')
    expect(pc.closed).toBe(true)
    change('online')
  })
  await wait()
  expect(network.requests()).toEqual([`GET ${host}/api/hello`, `GET ${host}/api/status`])
  expect(new Headers(network.mock.calls[0][1]?.headers).has('Authorization')).toBe(false)
  expect(result.current.client).not.toBe(old)
  await expect(old.stopSiren()).rejects.toThrow()
  view.rerender(<Feeds link={result.current} />)
  await wait()
  expect(network.requests().slice(2).sort()).toEqual([
    `GET ${host}/api/events`, `GET ${host}/api/events/stream`, `POST ${host}/api/whep`,
  ])
  network.mockClear()
  act(() => { visible() })
  await wait()
  view.rerender(<Feeds link={result.current} />)
  await wait()
  expect(network.requests()).toEqual([`GET ${host}/api/status`])
  expect(FakePeerConnection.instances).toHaveLength(2)
})

it('does not replay a queued adjustment or old controls on a freshly verified client', async () => {
  const { result } = open()
  await wait()
  const controls = renderHook((link: LinkedCamera) => ({
    run: useCommands(link).run,
    adjust: useAdjust(link, vi.fn()).adjust,
    save: useSettings(link.client, false).save,
  }), { initialProps: result.current })
  const old = controls.result.current
  act(() => {
    old.adjust({ zoom: 2 })
    old.adjust({ zoom: 3 })
  })
  await wait()
  expect(network.requests()).toContain(`POST ${host}/api/camera`)
  network.mockClear()
  network.mockImplementationOnce(proof)
  act(() => { change('online') })
  await wait()
  controls.rerender(result.current)
  act(() => {
    void old.run('flip', client => client.flipCamera())
    old.adjust({ zoom: 4 })
    old.save({ nightLight: true })
  })
  await wait(500)
  expect(network.requests()).toEqual([`GET ${host}/api/hello`, `GET ${host}/api/status`])
})

it('drops a pending volume edit if the same camera reconnects before the slider rests', async () => {
  const { result } = open()
  await wait()
  const settings = () => <CameraSettings link={result.current} onRename={vi.fn()} onRemove={vi.fn()} />
  const view = render(settings())
  await wait()
  const volume = () => screen.getByRole<HTMLInputElement>('slider', { name: 'Speaker volume' })
  fireEvent.change(volume(), { target: { value: '40' } })
  network.mockImplementationOnce(proof)
  act(() => { change('offline'); change('online') })
  await wait()
  view.rerender(settings())
  await wait(SLIDER_PAUSE_MS)
  expect(network.requests()).not.toContain(`POST ${host}/api/settings`)
  expect(volume().value).toBe('80')
  fireEvent.change(volume(), { target: { value: '50' } })
  await wait(SLIDER_PAUSE_MS)
  expect(network.requests().filter(request => request === `POST ${host}/api/settings`)).toHaveLength(1)
})

it('pauses plain HTTP until reload, including replacement links and late WHEP cleanup', async () => {
  vi.mocked(canSeal).mockReturnValue(false)
  FakePeerConnection.holdAnswer = true
  const { result, rerender } = open()
  await wait()
  const view = render(<LiveVideo link={result.current} fit="contain" />)
  await wait()
  expect(network.requests()).toContain(`POST ${host}/api/whep`)
  network.mockClear()
  act(() => { change('offline'); change('online'); visible() })
  view.rerender(<LiveVideo link={result.current} fit="contain" />)
  expect(screen.getByRole('status').textContent).toBe(
    'Network changed. Reconnect to your trusted camera network. Then reload this page.',
  )
  rerender([makeCamera({ port: 8081 })])
  await wait(120_000)
  expect(result.current.connection).toBe('paused')
  expect(network).not.toHaveBeenCalled()
})

it.each(['success', 'failure', 'timeout'])('keeps a connected tunnel during its first status request: %s', async outcome => {
  const service = 'https://perch.example'
  // The old address ignores cancellation. Its late proof must neither win nor delay a retry.
  let finishLocal!: () => void
  network.mockImplementationOnce(url => new Promise<Response>(resolve => { finishLocal = () => resolve(proof(url)) }))
  let answer!: (response: Response) => void
  const tunnel = {
    origin: 'http://away.invalid', iceServers: [], onLost: null, close: vi.fn(),
    fetch: vi.fn((_url: string, init?: RequestInit) => new Promise<Response>((resolve, reject) => {
      answer = resolve
      init?.signal?.addEventListener('abort', () => reject(new Error('aborted')))
    })),
  }
  const opening = vi.spyOn(tunnels, 'openTunnel').mockResolvedValue(tunnel)
  const { result } = open(makeCamera({ service }))
  await wait(HOME_FIRST_MS)
  const status = tunnel.fetch.mock.calls[0][1]?.signal
  act(() => { change('offline'); change('online'); visible() })
  await wait()
  expect(network.mock.calls[0][1]?.signal?.aborted).toBe(true)
  expect(status?.aborted).toBe(false)
  expect(tunnel.close).not.toHaveBeenCalled()
  expect(network.requests()).toEqual([`GET ${host}/api/hello`])
  if (outcome === 'success') {
    answer(jsonResponse(makeStatus({ service })))
    await wait()
    expect(result.current.tunnel).toBe(tunnel)
    expect(tunnel.close).not.toHaveBeenCalled()
  } else {
    if (outcome === 'failure') answer(jsonResponse({}, 503))
    await wait(outcome === 'timeout' ? REQUEST_TIMEOUT_MS : 0)
    expect(result.current.connection).toBe('offline')
    expect(tunnel.close).toHaveBeenCalledTimes(1)
    network.mockImplementationOnce(proof)
    await wait(1000)
    expect(network.requests().slice(1)).toEqual([`GET ${host}/api/hello`, `GET ${host}/api/status`])
    expect(result.current.connection).toBe('online')
  }
  const client = result.current.client
  network.mockClear()
  finishLocal()
  await wait()
  expect(result.current.client).toBe(client)
  expect(network).not.toHaveBeenCalled()
  expect(opening).toHaveBeenCalledTimes(1)
})

it('leaves a working tunnel alone and wakes it on online', async () => {
  const service = 'https://perch.example'
  const tunnel = {
    origin: 'http://away.invalid', iceServers: [], onLost: null, close: vi.fn(),
    fetch: vi.fn(async () => jsonResponse(makeStatus({ service }))),
  }
  vi.spyOn(tunnels, 'openTunnel').mockResolvedValue(tunnel)
  const { result } = open(makeCamera({ service }))
  await wait(HOME_FIRST_MS)
  expect(result.current.tunnel).toBe(tunnel)
  network.mockClear()
  act(() => { change('offline'); change('online') })
  await wait()
  expect(result.current.tunnel).toBe(tunnel)
  expect(tunnel.close).not.toHaveBeenCalled()
  expect(tunnel.fetch).toHaveBeenCalledTimes(2)
  expect(network).not.toHaveBeenCalled()
})

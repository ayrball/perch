import { act, render, renderHook } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import { App } from '../App'
import * as accounts from '../components/AccountGate'
import { LiveVideo } from '../components/LiveVideo'
import { useAdjust } from '../hooks/useAdjust'
import { useCameraLinks, type LinkedCamera } from '../hooks/useCameraLinks'
import { useCommands } from '../hooks/useCommands'
import { useSettings } from '../hooks/useSettings'
import { useSound } from '../hooks/useSound'
import * as keys from '../lib/awayKeys'
import { saveCameras, STORAGE_KEY } from '../lib/cameras'
import * as tunnels from '../lib/tunnel'
import { TUNNEL_CLEANUP_MS, tunnelRequestAllowed, whepDisconnect } from '../lib/whep'
import { FakePeerConnection, installFakeRtc } from '../test-utils/fakeRtc'
import { jsonResponse, makeCamera, makeStatus } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone } from '../test-utils/network'

const host = '192.168.1.50:8080'
const other = '192.168.1.51:8080'
const camera = makeCamera()
const wait = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const open = (initialProps = [camera]) =>
  renderHook(cameras => useCameraLinks(cameras, () => {}), { initialProps })

let network: ReturnType<typeof fakeNetwork>

beforeEach(() => {
  vi.useFakeTimers()
  installFakeRtc()
  vi.spyOn(keys, 'canSeal').mockReturnValue(false)
  network = fakeNetwork({
    [host]: fakePhone(),
    [other]: fakePhone({ status: makeStatus({ cameraId: 'cam-2', hosts: ['192.168.1.51'] }) }),
  })
  vi.stubGlobal('fetch', network)
})

it.each([
  { change: 'removal', next: [] },
  { change: 'code', next: [makeCamera({ token: 'other-code' })] },
  { change: 'port', next: [makeCamera({ port: 8081 })] },
  { change: 'service', next: [makeCamera({ service: 'https://perch.example' })] },
  { change: 'working host removed', next: [makeCamera({ hosts: ['192.168.1.52'] })] },
])('retires the exact client across A-B-A: $change', async ({ next }) => {
  const { result, rerender } = open()
  await wait()
  const old = result.current[0]
  const client = old.client!
  rerender(next)
  await wait()
  rerender([camera])
  await wait()
  const fresh = result.current[0]
  expect(fresh.client).not.toBe(client)
  expect(fresh.connection).toBe('online')
  network.mockClear()
  await expect(client.startSiren(10)).rejects.toThrow()
  await expect(client.getProof('nonce')).rejects.toThrow()
  act(() => old.applyStatus(makeStatus({ flashlight: true })))
  expect(result.current[0].status?.flashlight).toBe(false)
  expect(network).not.toHaveBeenCalled()
  act(() => fresh.applyStatus(makeStatus({ flashlight: true })))
  expect(result.current[0].status?.flashlight).toBe(true)
})

it('keeps a healthy camera through name, host and order changes and cancels only removed work', async () => {
  const garden = makeCamera({ id: 'cam-2', hosts: ['192.168.1.51'] })
  const { result, rerender } = open([camera, garden])
  await wait()
  const [front, back] = result.current
  network.mockClear()
  const renamed = { ...garden, name: 'Garden', hosts: ['192.168.1.52', ...garden.hosts] }
  rerender([renamed, camera])
  expect(result.current[0].client).toBe(back.client)
  expect(network).not.toHaveBeenCalled()

  const pending = (_url: string, init?: RequestInit) => new Promise<Response>((_resolve, reject) => {
    init?.signal?.addEventListener('abort', () => reject(new Error('aborted')))
  })
  network.mockImplementationOnce(pending).mockImplementationOnce(pending).mockImplementationOnce(pending)
  const signal = new AbortController().signal
  const work = Promise.allSettled([
    front.client!.setFlashlight(true), front.client!.getClip(1, signal),
    front.client!.streamEvents(signal, vi.fn(), vi.fn()),
  ])
  rerender([renamed])
  expect(network.mock.calls.map(([, init]) => init?.signal?.aborted)).toEqual([true, true, true])
  expect((await work).every(answer => answer.status === 'rejected')).toBe(true)
  expect(signal.aborted).toBe(false)
  expect(result.current[0].client).toBe(back.client)
  await expect(back.client!.getStatus()).resolves.toMatchObject({ cameraId: garden.id })
})

it('drops old controls, queued edits, late command results and rollbacks after re-pairing', async () => {
  const { result, rerender } = open()
  await wait()
  const controls = renderHook((link: LinkedCamera) => ({
    ...useCommands(link), ...useSettings(link.client, false), ...useAdjust(link, vi.fn()),
  }), { initialProps: result.current[0] })
  const old = controls.result.current
  let finish!: () => void
  const hold = new Promise<void>(resolve => { finish = resolve })
  act(() => {
    void old.run('flip', async () => { await hold; return makeStatus({ zoom: 3 }) }, { done: 'Done' })
    void old.run('light', async () => { await hold; throw new Error() }, { expected: { flashlight: true } })
    old.adjust({ zoom: 2 })
    old.adjust({ zoom: 3 })
    old.save({ nightLight: true })
  })
  rerender([])
  rerender([camera])
  await wait()
  controls.rerender(result.current[0])
  network.mockClear()
  act(() => {
    result.current[0].applyStatus(makeStatus({ flashlight: true, zoom: 2 }))
    void old.run('siren', client => client.startSiren(10))
    old.adjust({ zoom: 4 })
    old.save({ nightLight: true })
    void old.retry()
    finish()
  })
  await wait(500)
  expect(result.current[0].status).toMatchObject({ flashlight: true, zoom: 2 })
  expect(controls.result.current.notice).toBeNull()
  expect(network).not.toHaveBeenCalled()
})

it('closes old video and talk and deletes only their original sessions on an unchanged network', async () => {
  const { result, rerender } = open()
  await wait()
  const old = result.current[0]
  const video = render(<LiveVideo link={old} fit="contain" />)
  const track = { stop: vi.fn() }
  const getUserMedia = vi.fn(async () => ({ getAudioTracks: () => [track] }))
  vi.stubGlobal('navigator', Object.assign(Object.create(navigator), { mediaDevices: { getUserMedia } }))
  const sound = renderHook(() => useSound(old.whepUrl, camera.token, true, null, old.client!.networkSignal, old.client!.signal))
  act(() => void sound.result.current.startTalking())
  await wait()
  expect(FakePeerConnection.instances).toHaveLength(2)
  network.mockClear()
  rerender([makeCamera({ token: 'other-code', port: 8081 })])
  expect(track.stop).toHaveBeenCalledOnce()
  expect(FakePeerConnection.instances.every(pc => pc.closed)).toBe(true)
  video.unmount()
  act(() => void sound.result.current.startTalking())
  await wait()
  expect(getUserMedia).toHaveBeenCalledOnce()
  const deletes = network.mock.calls.filter(([, init]) => init?.method === 'DELETE')
  expect(deletes).toHaveLength(2)
  for (const [url, init] of deletes) {
    expect(url).toBe(old.whepUrl + '/session-1')
    expect(new Headers(init?.headers).get('Authorization')).toBe('Bearer ' + camera.token)
    expect(init?.redirect).toBe('error')
  }
})

it.each([false, true])('handles late WHEP cleanup after removal, network changed: %s', async changed => {
  const { result, rerender } = open()
  await wait()
  let answer!: (response: Response) => void
  network.mockClear()
  network.mockImplementationOnce(() => new Promise(resolve => { answer = resolve }))
  render(<LiveVideo link={result.current[0]} fit="contain" />)
  await wait()
  rerender([])
  expect(network.mock.calls[0][1]?.signal?.aborted).toBe(true)
  if (changed) act(() => { window.dispatchEvent(new Event('online')) })
  answer(new Response('answer', { status: 201, headers: { Location: '/api/whep/old' } }))
  await wait(5000)
  expect(network.requests()).toEqual(changed
    ? [`POST ${host}/api/whep`]
    : [`POST ${host}/api/whep`, `DELETE ${host}/api/whep/old`])
})

it('ends the old service wait before reusing a room on a different service', async () => {
  vi.mocked(keys.canSeal).mockReturnValue(true)
  vi.spyOn(keys, 'awayKeys').mockResolvedValue({
    room: 'room', auth: 'test', sealOffer: vi.fn(), openAnswer: vi.fn(), proof: vi.fn(),
  })
  const sockets: WebSocket[] = []
  vi.stubGlobal('WebSocket', class {
    close = vi.fn()
    constructor() { sockets.push(this as unknown as WebSocket) }
  })
  const { rerender } = open([makeCamera({ hosts: [], service: 'https://old.example' })])
  await wait()
  const first = sockets[0]
  first.onmessage!(new MessageEvent('message', { data: '{"t":"away"}' }))
  await wait()
  expect(first.close).not.toHaveBeenCalled()
  const ready = first.onmessage!.bind(first)
  rerender([makeCamera({ hosts: [], service: 'https://new.example' })])
  await wait()
  expect(first.close).toHaveBeenCalledOnce()
  expect(sockets).toHaveLength(2)
  const back = vi.fn()
  tunnels.cameraBack.add(back)
  try {
    ready(new MessageEvent('message', { data: '{"t":"ready"}' }))
    expect(back).not.toHaveBeenCalled()
  } finally {
    tunnels.cameraBack.delete(back)
  }
})

it.each(['success', 'timeout', 'late answer'])('keeps only original tunnel cleanup until completion or deadline: %s', async outcome => {
  vi.mocked(keys.canSeal).mockReturnValue(true)
  FakePeerConnection.holdAnswer = outcome === 'late answer'
  const service = 'https://perch.example'
  let finish!: () => void
  const send = vi.fn(async (url: string, init?: RequestInit): Promise<Response> => {
    if (!tunnelRequestAllowed(tunnel, init)) throw new Error('Retired')
    if (url.endsWith('/api/status')) return jsonResponse(makeStatus({ service, hosts: [] }))
    if (init?.method === 'POST') {
      return new Response('answer', { status: 201, headers: { Location: '/api/whep/original' } })
    }
    return new Promise(resolve => {
      finish = () => resolve(new Response(null))
      init?.signal?.addEventListener('abort', finish)
    })
  })
  const tunnel: tunnels.Tunnel = {
    origin: 'http://away.invalid', iceServers: [], onLost: null, close: vi.fn(), fetch: send,
  }
  vi.spyOn(tunnels, 'openTunnel').mockResolvedValue(tunnel)
  const { result, rerender } = open([makeCamera({ service, hosts: [] })])
  await wait()
  const old = result.current[0]
  render(<LiveVideo link={old} fit="contain" />)
  await wait()
  rerender([])
  await wait()
  expect(tunnel.close).not.toHaveBeenCalled()
  await expect(old.client!.startSiren(10)).rejects.toThrow()
  expect(tunnelRequestAllowed(tunnel, { method: 'POST' })).toBe(false)
  expect(tunnelRequestAllowed(tunnel, { method: 'DELETE' })).toBe(false)
  await whepDisconnect(tunnel.origin + '/api/whep/other', camera.token, tunnel)
  expect(send).toHaveBeenCalledTimes(3)
  const [url, init] = send.mock.calls[2]
  expect(tunnelRequestAllowed(tunnel, init)).toBe(false)
  expect(url).toBe(tunnel.origin + '/api/whep/original')
  expect(init?.method).toBe('DELETE')
  expect(new Headers(init?.headers).get('Authorization')).toBe('Bearer ' + camera.token)
  expect(init?.signal?.aborted).toBe(false)
  if (outcome === 'timeout') await wait(TUNNEL_CLEANUP_MS)
  else {
    finish()
    await wait()
  }
  expect(tunnel.close).toHaveBeenCalledOnce()
  await wait(TUNNEL_CLEANUP_MS)
  expect(tunnel.close).toHaveBeenCalledOnce()
  expect(network).not.toHaveBeenCalled()
})

it('rejects old tunnel calls even when the transport ignores close', async () => {
  vi.mocked(keys.canSeal).mockReturnValue(true)
  const service = 'https://perch.example'
  const tunnel = {
    origin: 'http://away.invalid', iceServers: [], onLost: null, close: vi.fn(),
    fetch: vi.fn(async () => jsonResponse(makeStatus({ service, hosts: [] }))),
  }
  vi.spyOn(tunnels, 'openTunnel').mockResolvedValue(tunnel)
  const { result, unmount } = open([makeCamera({ service, hosts: [] })])
  await wait()
  const client = result.current[0].client!
  unmount()
  expect(tunnel.close).toHaveBeenCalledOnce()
  await expect(client.flipCamera()).rejects.toThrow()
  expect(tunnel.fetch).toHaveBeenCalledOnce()
})

it.each([
  { change: 'removal', middle: [] },
  { change: 'active address removed', middle: [makeCamera({ hosts: ['192.168.1.99'] })] },
  { change: 'replacement', middle: [makeCamera({ token: 'obsolete-code', port: 8081 })] },
  { change: 'service', middle: [makeCamera({ service: 'https://obsolete.example' })] },
])('retires A on a delayed $change event when storage already contains A again', async ({ middle }) => {
  const garden = makeCamera({ id: 'cam-2', hosts: ['192.168.1.51'] })
  const final = [camera, garden]
  const a = JSON.stringify(final)
  const b = JSON.stringify([...middle, { ...garden, name: 'Old name', hosts: ['192.168.1.98', ...garden.hosts] }])
  saveCameras(final)
  render(<App />)
  await wait()
  await wait()
  const stream = (address: string) =>
    network.mock.calls.find(([url]) => url === `http://${address}/api/events/stream`)![1]!.signal!
  const front = stream(host)
  const back = stream(other)
  network.mockClear()
  const deliver = (oldValue: string, newValue: string) => act(() => {
    window.dispatchEvent(new StorageEvent('storage', { key: STORAGE_KEY, oldValue, newValue }))
  })
  // Both events are queued. The intermediate list is never authoritative for connections or saves.
  deliver(a, b)
  expect(front.aborted).toBe(true)
  expect(back.aborted).toBe(false)
  await wait()
  await wait()
  deliver(b, a)
  await wait()
  expect(localStorage.getItem(STORAGE_KEY)).toBe(a)
  expect(network.requests().filter(request => request.endsWith('/api/status'))).toEqual([`GET ${host}/api/status`])
  expect(network.requests().some(request => request.includes(other))).toBe(false)
  expect(JSON.stringify(network.mock.calls)).not.toContain('obsolete-code')
  expect(stream(host).aborted).toBe(false)
  expect(back.aborted).toBe(false)
})

it('ends the previous account even if both accounts have the same pairing', async () => {
  const account = vi.spyOn(accounts, 'useAccount')
  const select = (id: string) => account.mockReturnValue({ id, logout: vi.fn() })
  for (const id of ['one', 'two']) saveCameras([camera], STORAGE_KEY + '.' + id)
  select('one')
  const view = render(<App />)
  await wait()
  await wait()
  const first = FakePeerConnection.instances[0]
  const stream = network.mock.calls.find(([url]) => url.endsWith('/api/events/stream'))!
  select('two')
  view.rerender(<App />)
  expect(first.closed).toBe(true)
  expect(stream[1]?.signal?.aborted).toBe(true)
  await wait()
  await wait()
  expect(FakePeerConnection.instances).toHaveLength(2)
  expect(FakePeerConnection.instances[1].closed).toBe(false)
})

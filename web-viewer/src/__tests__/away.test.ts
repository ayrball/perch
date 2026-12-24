import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import vectors from '../../../service/test-vectors.json'
import { awayKeys } from '../lib/awayKeys'
import { CameraLink, HOME_FIRST_MS } from '../lib/cameraLink'
import { cleanService, parsePairingCode, type Camera } from '../lib/cameras'
import { cameraBack, httpOver, openTunnel, stopWaiting, usableServers } from '../lib/tunnel'
import { makeCamera, makeStatus, pairingCode } from '../test-utils/fixtures'

const SERVICE = 'https://perch.example'
const bytes = (text: string) => new TextEncoder().encode(text)
const settle = () => new Promise(resolve => setTimeout(resolve, 20))

class FakeChannel {
  binaryType = ''
  readyState = 'open'
  sent: (string | Uint8Array)[] = []
  closed = false
  onopen: (() => void) | null = null
  onmessage: ((event: { data: unknown }) => void) | null = null
  onclose: (() => void) | null = null
  onerror: (() => void) | null = null
  constructor(readonly label = 'http') {}
  send(data: string | Uint8Array) {
    if (this.closed) throw new Error('closed')
    this.sent.push(data)
  }
  close() {
    this.closed = true
  }
  get request() {
    return this.sent.map(part => (typeof part === 'string' ? '' : new TextDecoder().decode(part))).join('')
  }
  get confirmed() {
    return this.sent.reduce((sum, part) => (typeof part === 'string' ? sum + Number(part.slice(1)) : sum), 0)
  }
  receive(data: string | Uint8Array) {
    this.onmessage?.({ data: typeof data === 'string' ? data : data.slice().buffer })
  }
}

const over = (channel: FakeChannel, init?: RequestInit) =>
  httpOver(channel as unknown as RTCDataChannel, 'http://away-1.invalid/api/status?x=1', init)

describe('keys for watching from anywhere', () => {
  it('are the same as in the Android app', async () => {
    const keys = await awayKeys(vectors.token)
    const nonce = Uint8Array.from(vectors.nonce.match(/../g)!, pair => parseInt(pair, 16))
    expect(keys.auth).toBe(vectors.auth)
    expect(keys.room).toBe(vectors.room)
    expect(await keys.sealOffer(vectors.sdp, nonce)).toBe(vectors.offer)
    expect(await keys.openAnswer(vectors.answer, vectors.offer)).toBe(vectors.sdp)
    expect(await keys.proof(vectors.challenge)).toBe(vectors.proof)
  })

  it('refuse an answer to another offer, from another camera, or changed on the way', async () => {
    const keys = await awayKeys(vectors.token)
    expect(await keys.openAnswer(vectors.answer, `${vectors.offer}A`)).toBeNull()
    expect(await (await awayKeys('another-code')).openAnswer(vectors.answer, vectors.offer)).toBeNull()
    expect(await keys.openAnswer(vectors.answer.replace('L', 'M'), vectors.offer)).toBeNull()
    expect(await keys.openAnswer('%%', vectors.offer)).toBeNull()
  })
})

describe('one request through the tunnel', () => {
  it('sends a plain request and reads an answer that comes in pieces', async () => {
    const channel = new FakeChannel()
    const answer = over(channel, { method: 'POST', body: '{"on":true}', headers: { Authorization: 'Bearer code' } })
    expect(channel.request).toMatch(/^POST \/api\/status\?x=1 HTTP\/1\.1\r\n/)
    expect(channel.request).toContain('authorization: Bearer code\r\n')
    expect(channel.request).toContain('content-length: 11\r\n')
    expect(channel.request).toContain('x-perch-away: 1\r\n')
    expect(channel.request.endsWith('\r\n\r\n{"on":true}')).toBe(true)

    const text = 'HTTP/1.1 201 Created\r\nLocation: /api/whep/1\r\nContent-Length: 5\r\n\r\nhello'
    for (const char of text) channel.receive(bytes(char))
    const response = await answer
    expect(response.status).toBe(201)
    expect(response.headers.get('Location')).toBe('/api/whep/1')
    expect(await response.text()).toBe('hello')
    expect(channel.closed).toBe(true)
  })

  it('confirms only what was used, so a slow page is never flooded', async () => {
    const channel = new FakeChannel()
    const answer = over(channel)
    channel.receive(bytes('HTTP/1.1 200 OK\r\nContent-Length: 327680\r\n\r\n'))
    const reader = (await answer).body!.getReader()
    for (let i = 0; i < 19; i++) channel.receive(new Uint8Array(16384))
    await settle()
    expect(channel.confirmed).toBe(0)
    let received = 0
    for (let i = 0; i < 16; i++) received += (await reader.read()).value!.length
    expect(channel.confirmed).toBeGreaterThanOrEqual(128 * 1024)
    expect(channel.confirmed).toBeLessThanOrEqual(received + 100)
    channel.receive(new Uint8Array(16384))
    for (;;) {
      const { done, value } = await reader.read()
      if (done) break
      received += value.length
    }
    expect(received).toBe(327680)
  })

  it('reads an answer without a length until its end', async () => {
    const channel = new FakeChannel()
    const answer = over(channel)
    channel.receive(bytes('HTTP/1.1 200 OK\r\n\r\ndata: 1\n'))
    channel.receive(bytes('data: 2\n'))
    channel.receive('e')
    expect(await (await answer).text()).toBe('data: 1\ndata: 2\n')
  })

  it('fails when the answer is cut off, is a redirect, or the request is cancelled', async () => {
    const cut = new FakeChannel()
    const answer = over(cut)
    cut.receive(bytes('HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nhalf'))
    const response = await answer
    cut.onclose?.()
    await expect(response.text()).rejects.toThrow()

    const redirect = new FakeChannel()
    const redirected = over(redirect)
    redirect.receive(bytes('HTTP/1.1 302 Found\r\nLocation: http://other/\r\n\r\n'))
    await expect(redirected).rejects.toThrow('The camera can\'t be reached.')

    const abort = new AbortController()
    const channel = new FakeChannel()
    const cancelled = over(channel, { signal: abort.signal })
    abort.abort()
    await expect(cancelled).rejects.toThrow('Aborted')
    expect(channel.closed).toBe(true)
  })
})

/** A service and a camera. `seal` makes the camera's answer. */
class FakeSocket {
  static made: FakeSocket[] = []
  sent: string[] = []
  closed = false
  onmessage: ((event: { data: string }) => void) | null = null
  onerror: (() => void) | null = null
  onclose: (() => void) | null = null
  constructor(readonly url: string, readonly protocols: string[]) {
    FakeSocket.made.push(this)
  }
  send(data: string) {
    this.sent.push(data)
  }
  close() {
    this.closed = true
  }
  receive(message: object) {
    this.onmessage?.({ data: JSON.stringify(message) })
  }
}

class FakePeer extends EventTarget {
  static made: FakePeer[] = []
  iceGatheringState = 'complete'
  connectionState = 'new'
  localDescription: { sdp: string } | null = null
  remoteDescription: { sdp: string } | null = null
  onconnectionstatechange: (() => void) | null = null
  channels: FakeChannel[] = []
  closed = false
  constructor(readonly config: RTCConfiguration) {
    super()
    FakePeer.made.push(this)
  }
  createDataChannel(label: string) {
    const channel = new FakeChannel(label)
    this.channels.push(channel)
    return channel
  }
  createOffer = async () => ({ sdp: vectors.sdp })
  setLocalDescription = async (description: { sdp: string }) => void (this.localDescription = description)
  setRemoteDescription = async (description: { sdp: string }) => void (this.remoteDescription = description)
  close() {
    this.closed = true
  }
  become(state: string) {
    this.connectionState = state
    this.onconnectionstatechange?.()
  }
}

/** What the camera phone does with an offer. */
async function sealedAnswer(offer: string): Promise<string> {
  const encoder = new TextEncoder()
  const hmac = async (key: BufferSource, data: BufferSource) =>
    crypto.subtle.sign('HMAC', await crypto.subtle.importKey('raw', key, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']), data)
  const root = await hmac(encoder.encode('perch away v1'), encoder.encode(vectors.token))
  const raw = await hmac(root, new Uint8Array([...encoder.encode('answer'), 1]))
  const key = await crypto.subtle.importKey('raw', raw, 'AES-GCM', false, ['encrypt'])
  const hash = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', encoder.encode(offer))), b =>
    b.toString(16).padStart(2, '0')).join('')
  const iv = new Uint8Array(12)
  const additionalData = encoder.encode(`answer|${vectors.room}|${hash}`)
  const sealed = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData }, key, encoder.encode('camera-sdp'))
  return btoa(String.fromCharCode(...iv, ...new Uint8Array(sealed))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

async function introduceThem() {
  await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(1))
  const socket = FakeSocket.made[0]
  socket.receive({ t: 'ready', ice: [{ urls: ['stun:stun.example'] }] })
  await vi.waitFor(() => expect(socket.sent).toHaveLength(1))
  const { t, data } = JSON.parse(socket.sent[0]) as { t: string; data: string }
  expect(t).toBe('offer')
  socket.receive({ t: 'answer', data: await sealedAnswer(data) })
  await vi.waitFor(() => expect(FakePeer.made[0].remoteDescription).toEqual({ type: 'answer', sdp: 'camera-sdp' }))
  await settle()
  // The camera came back to the service while the tunnel opens: no need to ask again.
  socket.receive({ t: 'ready', ice: [] })
  await settle()
  expect(socket.sent).toHaveLength(1)
  FakePeer.made[0].become('connected')
  return { socket, pc: FakePeer.made[0] }
}

function answerStatus(channel: FakeChannel, status: unknown) {
  const body = bytes(JSON.stringify(status))
  channel.receive(bytes(`HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n`))
  channel.receive(body)
}

beforeEach(() => {
  FakeSocket.made = []
  FakePeer.made = []
  vi.stubGlobal('WebSocket', FakeSocket)
  vi.stubGlobal('RTCPeerConnection', FakePeer)
})
afterEach(() => vi.unstubAllGlobals())

describe('the tunnel', () => {
  it('opens through the service, which never gets the code or a readable offer', async () => {
    const opening = openTunnel(SERVICE, vectors.token, new AbortController().signal)
    const { socket, pc } = await introduceThem()
    const tunnel = await opening
    expect(socket.url).toBe(`wss://perch.example/v1/rooms/${vectors.room}/viewer`)
    expect(socket.protocols).toEqual(['perch1', `key.${vectors.auth}`])
    expect(JSON.stringify([socket.url, socket.protocols, socket.sent])).not.toContain(vectors.token)
    expect(socket.closed).toBe(true)
    expect(tunnel.iceServers).toEqual([{ urls: ['stun:stun.example'] }])

    const lost = vi.fn()
    tunnel.onLost = lost
    const request = tunnel.fetch(`${tunnel.origin}/api/status`)
    pc.become('failed')
    await expect(request).rejects.toThrow()
    await expect(tunnel.fetch(`${tunnel.origin}/api/status`)).rejects.toThrow()
    expect(lost).toHaveBeenCalledTimes(1)
    expect(pc.closed).toBe(true)
  })

  it('asks again when the camera comes back to the service', async () => {
    const abort = new AbortController()
    const opening = openTunnel(SERVICE, vectors.token, abort.signal)
    await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(1))
    const [socket] = FakeSocket.made
    socket.receive({ t: 'ready', ice: [] })
    socket.receive({ t: 'ready', ice: [] })
    await vi.waitFor(() => expect(socket.sent).toHaveLength(2))
    expect(socket.sent[1]).toBe(socket.sent[0])
    expect(FakePeer.made).toHaveLength(1)
    abort.abort()
    await expect(opening).rejects.toThrow()
    expect(socket.closed).toBe(true)
    expect(FakePeer.made[0].closed).toBe(true)
  })

  it('asks on a new connection after the page was asleep', async () => {
    const opening = openTunnel(SERVICE, vectors.token, new AbortController().signal)
    await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(1))
    FakeSocket.made[0].receive({ t: 'away' })
    await expect(opening).rejects.toThrow()

    stopWaiting()
    expect(FakeSocket.made[0].closed).toBe(true)
    const abort = new AbortController()
    const again = openTunnel(SERVICE, vectors.token, abort.signal)
    await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(2))
    abort.abort()
    await expect(again).rejects.toThrow()
  })

  it('leaves out servers that would make the browser refuse the whole list', () => {
    const login = { username: 'u', credential: 'c' }
    expect(
      usableServers([
        { urls: ['garbage', 'stun:a.example:3478'] },
        { urls: ['turn:a.example:3478'] },
        { urls: ['turns:a.example:443?transport=tcp'], ...login },
        null,
      ]),
    ).toEqual([{ urls: ['stun:a.example:3478'] }, { urls: ['turns:a.example:443?transport=tcp'], ...login }])
    expect(usableServers('x')).toEqual([])
  })

  it('gives up at once when the camera is not there', async () => {
    const opening = openTunnel(SERVICE, vectors.token, new AbortController().signal)
    await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(1))
    FakeSocket.made[0].receive({ t: 'away' })
    await expect(opening).rejects.toThrow('The camera can\'t be reached.')

    // It hears from the same connection when the camera is back, and does not ask again until then.
    expect(FakeSocket.made[0].closed).toBe(false)
    await expect(openTunnel(SERVICE, vectors.token, new AbortController().signal)).rejects.toThrow()
    expect(FakeSocket.made).toHaveLength(1)
    const back = vi.fn()
    cameraBack.add(back)
    FakeSocket.made[0].receive({ t: 'ready', ice: [] })
    expect(back.mock.calls).toEqual([[vectors.token]])
    cameraBack.delete(back)
    expect(FakeSocket.made[0].closed).toBe(true)
    const abort = new AbortController()
    const again = openTunnel(SERVICE, vectors.token, abort.signal)
    await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(2))
    abort.abort()
    await expect(again).rejects.toThrow()
  })
})

describe('a camera that can be reached from anywhere', () => {
  const camera = makeCamera({ token: vectors.token, service: SERVICE, hosts: ['192.168.1.50'] })
  const start = (from: Camera) => {
    const learned: Camera[] = []
    const link = new CameraLink(from, () => undefined, updated => learned.push(updated))
    link.start()
    return { link, learned }
  }
  const proofOf = async (url: string, token: string) =>
    Response.json({ cameraId: 'cam-1', proof: await (await awayKeys(token)).proof(new URL(url).searchParams.get('challenge')!) })

  it('uses the address at home when it proves to be the camera, and leaves the service alone', async () => {
    vi.stubGlobal('fetch', vi.fn(async (url: string) =>
      url.includes('/api/hello') ? proofOf(url, vectors.token) : Response.json(makeStatus({ service: SERVICE }))))
    const { link } = start(camera)
    await vi.waitFor(() => expect(link.state.connection).toBe('online'))
    expect(link.state.tunnel).toBeNull()
    await new Promise(resolve => setTimeout(resolve, HOME_FIRST_MS + 100))
    expect(FakeSocket.made).toHaveLength(0)
    link.stop()
  })

  it('never sends the code to a stranger at the same address, and takes the tunnel', async () => {
    const network = vi.fn(async (_url: string, _init?: RequestInit) => Response.json({ hello: 'router' }))
    vi.stubGlobal('fetch', network)
    const { link, learned } = start(camera)
    await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(1), { timeout: 3000 })
    const { pc } = await introduceThem()
    await vi.waitFor(() => expect(pc.channels).toHaveLength(2))
    answerStatus(pc.channels[1], makeStatus({ service: SERVICE, hosts: ['10.0.0.9'] }))
    await vi.waitFor(() => expect(link.state.connection).toBe('online'))
    expect(link.state.whepUrl).toBe(`${link.state.tunnel!.origin}/api/whep`)
    expect(learned[learned.length - 1]).toMatchObject({ service: SERVICE, hosts: ['10.0.0.9'] })
    expect(JSON.stringify(network.mock.calls)).not.toContain(vectors.token)

    pc.become('failed')
    expect(link.state).toMatchObject({ connection: 'offline', tunnel: null, client: null })
    link.stop()
  })

  it('connects at once when the camera is back', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => { throw new TypeError('no network') }))
    const { link } = start(makeCamera({ token: vectors.token, service: SERVICE, hosts: [] }))
    await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(1))
    FakeSocket.made[0].receive({ t: 'away' })
    await vi.waitFor(() => expect(link.state.connection).toBe('offline'))
    FakeSocket.made[0].receive({ t: 'ready', ice: [] })
    await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(2), { timeout: 500 })
    link.stop()
  })

  it('says that the code is old when the camera itself answers with another one', async () => {
    vi.stubGlobal('fetch', vi.fn(async (url: string) => proofOf(url, 'the-new-code')))
    const { link } = start(camera)
    await vi.waitFor(() => expect(FakeSocket.made).toHaveLength(1), { timeout: 3000 })
    FakeSocket.made[0].receive({ t: 'away' })
    await vi.waitFor(() => expect(link.state.connection).toBe('unauthorized'))
    link.stop()
    FakeSocket.made[0].onclose?.()
  })

  it('needs no address at home', () => {
    const code = { v: 1, id: 'cam-1', name: 'Door', port: 8080, token: vectors.token, hosts: [] }
    expect(parsePairingCode(pairingCode({ ...code, service: SERVICE }))).toMatchObject({ hosts: [], service: SERVICE })
    expect(parsePairingCode(pairingCode(code))).toBeNull()
    expect(parsePairingCode(pairingCode({ ...code, service: 'http://evil.example' }))).toBeNull()
  })

  it('only takes safe addresses of a service', () => {
    expect(cleanService(' https://perch.example/ ')).toBe(SERVICE)
    expect(cleanService('http://localhost:8787')).toBe('http://localhost:8787')
    for (const bad of ['http://perch.example', 'https://a@b.example', 'https://b.example/path', 'ftp://b', 5, null]) {
      expect(cleanService(bad)).toBeNull()
    }
  })
})

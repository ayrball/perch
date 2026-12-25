// Runs the real service in Cloudflare's local runtime and talks to it over WebSockets.
import assert from 'node:assert/strict'
import { createHash, randomBytes } from 'node:crypto'
import { existsSync, mkdirSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { after, before, describe, test } from 'node:test'
import { unstable_startWorker } from 'wrangler'

const root = new URL('..', import.meta.url)
const ICE = [{ urls: ['turn:test:1'], username: 'u', credential: 'c' }]
let worker
let base

before(async () => {
  if (!existsSync(new URL('public/index.html', root))) {
    mkdirSync(new URL('public/', root), { recursive: true })
    writeFileSync(new URL('public/index.html', root), '<!doctype html><title>Perch</title>')
  }
  const probe = createServer()
  await new Promise(resolve => probe.listen(0, '127.0.0.1', resolve))
  const { port } = probe.address()
  await new Promise(resolve => probe.close(resolve))
  worker = await unstable_startWorker({
    config: new URL('wrangler.jsonc', root).pathname.replace(/^\/([A-Za-z]:)/, '$1'),
    bindings: { TEST_ICE_SERVERS: { type: 'plain_text', value: JSON.stringify(ICE) } },
    dev: { server: { hostname: '127.0.0.1', port }, watch: false, logLevel: 'error', inspector: false, persist: false },
  })
  await worker.ready
  base = `127.0.0.1:${port}`
}, { timeout: 60_000 })
after(() => worker?.dispose())

const newRoom = () => {
  const key = randomBytes(32)
  return { key: key.toString('hex'), room: createHash('sha256').update(key).digest('hex') }
}

function join({ key, room }, role) {
  const socket = new WebSocket(`ws://${base}/v1/rooms/${room}/${role}`, ['perch1', `key.${key}`])
  const messages = []
  const waiting = []
  let closed
  const settle = () => {
    while (waiting.length && messages.length) waiting.shift().resolve(messages.shift())
    if (closed) while (waiting.length) waiting.shift().reject(new Error(`closed ${closed.code} ${closed.reason}`))
  }
  socket.onmessage = event => { messages.push(JSON.parse(event.data)); settle() }
  const ended = new Promise(resolve => { socket.onclose = event => { closed = event; settle(); resolve(event) } })
  return {
    socket, ended, messages,
    opened: new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = () => reject(new Error('refused')) }),
    next: () => new Promise((resolve, reject) => { waiting.push({ resolve, reject }); settle() }),
    send: message => socket.send(JSON.stringify(message)),
  }
}

async function joined(room, role) {
  const seat = join(room, role)
  await seat.opened
  return seat
}

// Node's WebSocket needs 10 s to notice that the other side closed, so the tests run side by side.
describe('service', { concurrency: true }, () => {
test('introduces a viewer to its camera', async () => {
  const room = newRoom()
  const camera = await joined(room, 'camera')
  const viewer = await joined(room, 'viewer')
  assert.equal(viewer.socket.protocol, 'perch1')
  assert.deepEqual(await viewer.next(), { t: 'ready', ice: ICE })
  viewer.send({ t: 'offer', data: 'sealed offer' })
  const offer = await camera.next()
  assert.equal(offer.t, 'offer')
  assert.equal(offer.data, 'sealed offer')
  assert.deepEqual(offer.ice, ICE)
  camera.send({ t: 'answer', to: offer.from, data: 'sealed answer' })
  assert.deepEqual(await viewer.next(), { t: 'answer', data: 'sealed answer' })
})

test('a viewer hears when the camera comes, and answers reach only the right one', async () => {
  const room = newRoom()
  const [first, second] = [await joined(room, 'viewer'), await joined(room, 'viewer')]
  assert.deepEqual(await first.next(), { t: 'away' })
  assert.deepEqual(await second.next(), { t: 'away' })
  const camera = await joined(room, 'camera')
  assert.equal((await first.next()).t, 'ready')
  assert.equal((await second.next()).t, 'ready')
  second.send({ t: 'offer', data: 'two' })
  camera.send({ t: 'answer', to: (await camera.next()).from, data: 'for two' })
  assert.equal((await second.next()).data, 'for two')
  assert.equal(first.messages.length, 0)
})

test('rooms are separate', async () => {
  await joined(newRoom(), 'camera')
  const viewer = await joined(newRoom(), 'viewer')
  assert.deepEqual(await viewer.next(), { t: 'away' })
})

test('the address of a room opens nothing without its key', async () => {
  const { room } = newRoom()
  await assert.rejects(join({ room, key: newRoom().key }, 'viewer').opened)
  await assert.rejects(join({ room, key: 'x' }, 'camera').opened)
  const plain = await fetch(`http://${base}/v1/rooms/${room}/viewer`)
  assert.equal(plain.status, 426)
})

test('a camera that connects again replaces its old connection', async () => {
  const room = newRoom()
  const old = await joined(room, 'camera')
  const now = await joined(room, 'camera')
  assert.equal((await old.ended).code, 4000)
  const viewer = await joined(room, 'viewer')
  assert.equal((await viewer.next()).t, 'ready')
  viewer.send({ t: 'offer', data: 'x' })
  assert.equal((await now.next()).data, 'x')
})

test('a viewer cannot act as the camera, and nonsense is ignored', async () => {
  const room = newRoom()
  const camera = await joined(room, 'camera')
  const viewer = await joined(room, 'viewer')
  await viewer.next()
  viewer.send({ t: 'answer', to: 'x', data: 'x' })
  viewer.socket.send('not json')
  viewer.send({ t: 'offer', data: 5 })
  viewer.send({ t: 'offer', data: 'real' })
  assert.equal((await camera.next()).data, 'real')
})

test('too much is cut off', async () => {
  const room = newRoom()
  const big = await joined(room, 'viewer')
  big.socket.send('x'.repeat(64 * 1024 + 1))
  assert.equal((await big.ended).code, 1009)
  const busy = await joined(room, 'viewer')
  for (let i = 0; i < 121; i++) busy.socket.send('{}')
  assert.equal((await busy.ended).code, 4008)
  const viewers = []
  for (let i = 0; i < 9; i++) viewers.push(await joined(room, 'viewer'))
  assert.equal((await viewers[0].ended).code, 4001)
  assert.equal(viewers[1].socket.readyState, WebSocket.OPEN)
})

test('serves the web viewer', async () => {
  const page = await fetch(`http://${base}/`)
  assert.equal(page.status, 200)
  assert.match(await page.text(), /Perch/)
  assert.deepEqual(await (await fetch(`http://${base}/v1/health`)).json(), { ok: true })
})
})

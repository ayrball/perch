// In-process configuration only. No target URL, provider, .dev.vars or real TURN credentials.
import assert from 'node:assert/strict'
import { fixture, newRoom } from '../test/local.mjs'

const rooms = Number(process.argv[2] ?? 24)
if (!Number.isInteger(rooms) || rooms < 1 || rooms > 50) throw new Error('Choose 1 to 50 rooms')
const f = await fixture()
const timeout = setTimeout(() => { console.error('Simulation timed out'); process.exit(1) }, 30000)
const start = performance.now()
try {
  const samples = await Promise.allSettled(Array.from({ length: rooms }, async (_, i) => {
    const began = performance.now()
    const room = newRoom()
    const token = await f.token('sim-' + i)
    const camera = f.join(room, 'camera', await f.ticket(token, room, 'camera'))
    await camera.opened
    const viewer = f.join(room, 'viewer', await f.ticket(token, room, 'viewer'))
    try {
      await viewer.opened
      assert.equal((await viewer.next).t, 'ready')
      const answer = new Promise(resolve => { viewer.ws.onmessage = e => resolve(JSON.parse(e.data)) })
      viewer.ws.send(JSON.stringify({ t: 'offer', data: 'offer-' + i }))
      const offer = await camera.next
      assert.equal(offer.data, 'offer-' + i)
      camera.ws.send(JSON.stringify({ t: 'answer', to: offer.from, data: 'answer-' + i }))
      assert.equal((await answer).data, 'answer-' + i)
      return Math.round(performance.now() - began)
    } finally {
      camera.ws.close()
      viewer.ws.close()
    }
  }))
  const durations = samples.filter(s => s.status === 'fulfilled').map(s => s.value).sort((a, b) => a - b)
  const percentile = p => durations[Math.ceil(durations.length * p) - 1] ?? null
  console.log({ rooms, completed: durations.length, failures: rooms - durations.length,
    elapsedMs: Math.round(performance.now() - start), p50Ms: percentile(.5), p95Ms: percentile(.95),
    relayRequests: f.grants.length })
  assert.equal(f.grants.length, 0)
  const failed = samples.find(s => s.status === 'rejected')
  if (failed) throw failed.reason
} finally {
  clearTimeout(timeout)
  await f.worker.dispose()
}

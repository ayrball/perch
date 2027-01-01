// Six requests per installation. Stay within the single loopback IP's 120-request budget.
import assert from 'node:assert/strict'
import { pushFixture } from '../test/push-local.mjs'

const count = 20
const { f, messages } = await pushFixture()
const start = performance.now()
let requests = 0
try {
  const pairs = await Promise.all(Array.from({ length: count }, async (_, i) => ({
    old: await f.token('old-' + i), current: await f.token('new-' + i),
    registration: { device: 'viewer', token: 'mock-' + i },
  })))
  async function batch(action, login, body = () => ({})) {
    await Promise.all(pairs.map(async pair => {
      const response = await fetch(new URL('/v1/push/' + action, f.base), {
        method: 'POST', headers: { Authorization: 'Bearer ' + pair[login], 'Content-Type': 'application/json' },
        body: JSON.stringify(body(pair)), signal: AbortSignal.timeout(15000),
      })
      assert.equal(response.status, 200)
      assert.deepEqual(await response.json(), { ok: true })
      requests++
    }))
  }
  await batch('register', 'old', p => p.registration)
  await batch('register', 'current', p => p.registration)
  const event = () => ({ eventId: 'c5cff17e-1e4d-4cd7-8ab7-5707318bcc62' })
  await batch('wake', 'old', event)
  assert.equal(messages.length, 0)
  await batch('wake', 'current', event)
  assert.equal(messages.length, count)
  assert.deepEqual(new Set(messages.map(m => m.message.token)), new Set(pairs.map(p => p.registration.token)))
  for (const { message } of messages) assert.deepEqual(message.data, { perch: 'wake' })
  await batch('remove', 'current', () => ({ device: 'viewer' }))
  await batch('wake', 'current')
  assert.equal(messages.length, count)
  console.log({ accounts: count * 2, transfers: count, requests, mockSends: messages.length,
    staleSends: 0, elapsedMs: Math.round(performance.now() - start) })
} finally {
  await f.worker.dispose()
}

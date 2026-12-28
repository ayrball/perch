import assert from 'node:assert/strict'
import { createHmac, randomUUID } from 'node:crypto'
import { test } from 'node:test'
import { generateKeyPair } from 'jose'
import { fixture, newRoom } from './local.mjs'

const now = () => Math.floor(Date.now() / 1000)
async function setup(t, config) {
  const f = await fixture(config)
  t.after(() => f.worker.dispose())
  const jwt = await f.token('owner')
  const status = async () => (await f.api(jwt)).json()
  const { accountId } = await status()
  const room = newRoom()
  async function join(role, token = jwt) {
    const seat = f.join(room, role, await f.ticket(token, room, role))
    await seat.opened
    return seat
  }
  const event = (created, status = 'active', price = 'price_demo') => ({
    object: 'event', type: 'customer.subscription.updated', created, id: 'evt_' + randomUUID(),
    livemode: false, data: { object: {
      id: 'sub_local', object: 'subscription', livemode: false, status, metadata: { perch_account: accountId },
      items: { data: [{ current_period_end: created + 3600, price: { id: price, livemode: false } }] },
    } },
  })
  async function post(payload, timestamp = now(), secret = f.secret) {
    const body = JSON.stringify(payload)
    const mac = createHmac('sha256', secret).update(timestamp + '.' + body).digest('hex')
    return (await fetch(new URL('/v1/stripe/webhook', f.base), {
      method: 'POST', body, headers: { 'Stripe-Signature': 't=' + timestamp + ',v1=' + mac + ',v0=legacy' },
    })).status
  }
  return { ...f, room, jwt, status, joinRole: join, event, post }
}

test('only signed, scoped user access tokens from allowed clients reach accounts', async t => {
  const f = await setup(t)
  assert.match((await f.status()).accountId, /^[a-f0-9]{64}$/)
  for (const extra of [{ iss: 'https://other.invalid/' }, { aud: 'web' }, { azp: 'other' },
    { sub: 'app@clients' }, { exp: now() - 1 }, { iat: now() - 3601 }, { scope: 'openid' }]) {
    assert.equal((await f.api(await f.token('owner', extra))).status, 401)
  }
  const other = await generateKeyPair('RS256')
  assert.equal((await f.api(await f.token('owner', {}, other.privateKey))).status, 401)
  assert.equal((await f.api('bad')).status, 401)
  assert.equal((await f.api(f.jwt, { room: f.room.room, role: 'admin' })).status, 400)
  assert.equal((await f.api(f.jwt, { room: 'x'.repeat(2048), role: 'viewer' })).status, 400)
})

test('tickets require the room key, bind role and room, and allow only one concurrent redemption', async t => {
  const f = await setup(t)
  const ticket = await f.ticket(f.jwt, f.room, 'viewer')
  await Promise.all([f.join(f.room, 'viewer'), f.join(f.room, 'camera', ticket),
    f.join(newRoom(), 'viewer', ticket), f.join({ ...f.room, key: newRoom().key }, 'viewer', ticket)].map(seat => assert.rejects(seat.opened)))
  const attempts = await Promise.allSettled([1, 2].map(() => f.join(f.room, 'viewer', ticket).opened))
  assert.equal(attempts.filter(a => a.status === 'fulfilled').length, 1)
  assert.equal((await f.status()).usage.tickets, 1)
})

test('same room key cannot connect different accounts, free accounts get direct connections only', async t => {
  const f = await setup(t, { PUBLIC_RELAY: 'on' })
  await f.joinRole('camera')
  assert.deepEqual(await (await f.joinRole('viewer', await f.token('other'))).next, { t: 'away' })
  const ready = await (await f.joinRole('viewer')).next
  assert.equal(ready.t, 'ready')
  assert.match(ready.ice[0].urls[0], /^stun:/)
  assert.equal(f.grants.length, 0)
})

test('pending ticket limit holds under concurrent requests', async t => {
  const f = await setup(t)
  const attempts = await Promise.all(Array.from({ length: 20 }, () =>
    f.api(f.jwt, { room: f.room.room, role: 'viewer' })))
  assert.equal(attempts.filter(r => r.status === 201).length, 16)
  assert.equal(attempts.filter(r => r.status === 429).length, 4)
  assert.equal((await f.status()).usage.tickets, 16)
})

test('rejects unsigned, stale, future and live events; enforces price, expiry and ordering', async t => {
  const f = await setup(t)
  const at = now() - 10
  const active = f.event(at)
  assert.equal(await f.post(active, now(), 'wrong'), 400)
  assert.equal(await f.post(active, now() - 400), 400)
  assert.equal(await f.post(active, now() + 400), 400)
  assert.equal(await f.post({ ...active, livemode: true }), 400)
  assert.equal(await f.post(f.event(at - 4000)), 200)
  assert.equal((await f.status()).plan, 'free')
  assert.equal(await f.post(f.event(at - 1, 'active', 'price_other')), 200)
  assert.equal((await f.status()).plan, 'free')
  assert.equal(await f.post(active), 200)
  assert.equal(await f.post(active), 200)
  assert.equal((await f.status()).plan, 'plus_test')
  assert.equal(await f.post(f.event(at, 'past_due')), 200)
  assert.equal(await f.post(active), 200)
  assert.equal((await f.status()).plan, 'free')
  assert.equal(await f.post(f.event(at + 1)), 200)
  assert.equal(await f.post({ ...f.event(at + 2), type: 'customer.subscription.deleted' }), 200)
  assert.equal(await f.post(active), 200)
  assert.equal((await f.status()).plan, 'free')
})

test('relay defaults off even for an active test subscription', async t => {
  const f = await setup(t)
  assert.equal(await f.post(f.event(now())), 200)
  await f.joinRole('camera')
  assert.match((await (await f.joinRole('viewer')).next).ice[0].urls[0], /^stun:/)
  assert.equal(f.grants.length, 0)
})

test('relay checks entitlement again on an existing socket after cancellation', async t => {
  const f = await setup(t, { PUBLIC_RELAY: 'on' })
  const at = now() - 5
  assert.equal(await f.post(f.event(at)), 200)
  const camera = await f.joinRole('camera')
  const viewer = await f.joinRole('viewer')
  assert.equal((await viewer.next).ice[0].credential, 'fake')
  assert.equal(await f.post(f.event(at + 1, 'canceled')), 200)
  viewer.ws.send(JSON.stringify({ t: 'offer', data: 'sealed' }))
  assert.match((await camera.next).ice[0].urls[0], /^stun:/)
  assert.deepEqual(f.grants, [{ ttl: 25_200 }])
  assert.equal((await f.status()).usage.relayGrants, 1)
})

test('a free account cannot exceed 60 tickets across rooms', async t => {
  const f = await setup(t)
  for (let i = 0; i < 60; i++) {
    const room = newRoom()
    const viewer = f.join(room, 'viewer', await f.ticket(f.jwt, room, 'viewer'))
    await viewer.opened
    viewer.ws.close()
  }
  assert.equal((await f.api(f.jwt, { room: f.room.room, role: 'camera' })).status, 429)
  assert.equal((await f.status()).usage.tickets, 60)
})

test('relay quota stops credential requests and keeps direct signaling available', async t => {
  const f = await setup(t, { PUBLIC_RELAY: 'on' })
  assert.equal(await f.post(f.event(now())), 200)
  const camera = await f.joinRole('camera')
  const viewer = await f.joinRole('viewer')
  await viewer.next
  for (let i = 1; i <= 48; i++) {
    const message = new Promise(resolve => { camera.ws.onmessage = e => resolve(JSON.parse(e.data)) })
    viewer.ws.send(JSON.stringify({ t: 'offer', data: 'sealed' }))
    const offer = await message
    assert.equal(offer.t, 'offer')
    assert.match(offer.ice[0].urls[0], i < 48 ? /^turn:/ : /^stun:/)
  }
  assert.equal(f.grants.length, 48)
  assert.equal((await f.status()).usage.relayGrants, 48)
})

test('unknown mode and missing public identity configuration never fall back to private', async t => {
  for (const config of [{ ACCESS_MODE: 'publci' }, { AUTH0_AUDIENCE: '' }]) {
    const f = await fixture(config)
    t.after(() => f.worker.dispose())
    assert.equal((await f.api(await f.token('owner'))).status, 503)
    await assert.rejects(f.join(newRoom(), 'camera').opened)
  }
})

test('the deployment relay switch overrides public grants', async t => {
  const f = await setup(t, { RELAY: 'off', PUBLIC_RELAY: 'on' })
  assert.equal(await f.post(f.event(now())), 200)
  await f.joinRole('camera')
  assert.match((await (await f.joinRole('viewer')).next).ice[0].urls[0], /^stun:/)
  assert.equal(f.grants.length, 0)
})

test('independent subscriptions retain coverage across overlap, replacement and late cancellation', async t => {
  const f = await setup(t)
  const at = now() - 60
  function change(id, offset, period, status = 'active') {
    const event = f.event(at + offset, status)
    event.data.object.id = id
    event.data.object.items.data[0].current_period_end = at + period
    if (status === 'canceled') event.type = 'customer.subscription.deleted'
    return event
  }
  const replacement = change('sub_B', 1, 7200)
  assert.equal(await f.post(change('sub_A', 10, 3600)), 200)
  assert.equal(await f.post(replacement), 200)
  assert.equal((await f.status()).expiresAt, (at + 7200) * 1000)
  assert.equal(await f.post(change('sub_A', 12, 3600, 'canceled')), 200)
  assert.equal((await f.status()).plan, 'plus_test')
  assert.equal(await f.post(change('sub_C', 15, 4800)), 200)
  assert.equal(await f.post(change('sub_B', 16, 7200, 'canceled')), 200)
  assert.equal(await f.post(replacement), 200)
  assert.equal((await f.status()).expiresAt, (at + 4800) * 1000)
  assert.equal(await f.post(change('sub_C', 18, 4800, 'past_due')), 200)
  assert.equal((await f.status()).plan, 'free')
})

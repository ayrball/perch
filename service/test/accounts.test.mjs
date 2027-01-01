import assert from 'node:assert/strict'
import { createHmac, randomUUID } from 'node:crypto'
import { test } from 'node:test'
import { generateKeyPair } from 'jose'
import { Response as MiniflareResponse } from 'miniflare'
import { fixture, newRoom } from './local.mjs'

const now = () => Math.floor(Date.now() / 1000)
async function setup(t, config, made) {
  const f = made ?? await fixture(config)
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
  assert.deepEqual(f.grants, [{ ttl: 25_200, customIdentifier: (await f.status()).accountId }])
  assert.equal((await f.status()).usage.relayGrants, 1)
})

test('a free account cannot exceed 60 viewer tickets, and they never keep its camera offline', async t => {
  const f = await setup(t)
  for (let i = 0; i < 60; i++) {
    const room = newRoom()
    const viewer = f.join(room, 'viewer', await f.ticket(f.jwt, room, 'viewer'))
    await viewer.opened
    viewer.ws.close()
  }
  assert.equal((await f.api(f.jwt, { room: f.room.room, role: 'viewer' })).status, 429)
  await f.joinRole('camera')
  const { usage, limits } = await f.status()
  assert.deepEqual([usage.tickets, usage.cameraTickets, limits.cameraTickets], [60, 1, 240])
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

test('a family member with their own account meets the camera only in a shared room', async t => {
  const f = await setup(t, { PUBLIC_RELAY: 'on' })
  assert.equal(await f.post(f.event(now())), 200)
  const guest = await f.token('guest')
  const join = async (jwt, room, role, shared) => {
    const res = await f.api(jwt, { room: room.room, role, ...(shared !== undefined && { shared }) })
    const seat = f.join(room, role, (await res.json()).ticket)
    await seat.opened
    return seat
  }
  await f.joinRole('camera')
  assert.deepEqual(await (await join(guest, f.room, 'viewer', true)).next, { t: 'away' })
  const family = newRoom()
  await join(f.jwt, family, 'camera', true)
  assert.deepEqual(await (await join(guest, family, 'viewer', false)).next, { t: 'away' })
  const ready = await (await join(guest, family, 'viewer', true)).next
  assert.equal(ready.t, 'ready')
  assert.match(ready.ice[0].urls[0], /^turn:/)
  // A family member can't take the camera's place, and family rooms have their own tickets.
  await assert.rejects(join(guest, family, 'camera', true))
  await join(f.jwt, family, 'camera', true)
  const { usage } = await f.status()
  assert.deepEqual([usage.cameraTickets, usage.familyTickets], [1, 2])
  // The owner of the camera pays for the relay.
  assert.ok((await f.status()).usage.relayGrants >= 1)
  assert.equal((await (await f.api(guest)).json()).usage.relayGrants, 0)
  assert.equal((await f.api(guest, { room: family.room, role: 'viewer', shared: 'yes' })).status, 400)
})

test('a first payment counts when Stripe sends both events in the same second, in either order', async t => {
  for (const order of [['incomplete', 'active'], ['active', 'incomplete']]) {
    const f = await setup(t)
    const at = now() - 5
    for (const status of order) assert.equal(await f.post(f.event(at, status)), 200)
    assert.equal((await f.status()).plan, 'plus_test')
    assert.equal(await f.post(f.event(at, 'past_due')), 200)
    assert.equal(await f.post(f.event(at, 'incomplete')), 200)
    assert.equal((await f.status()).plan, 'free')
  }
})

test('a new price keeps earlier subscribers, and other products are not refused', async t => {
  const f = await setup(t, { STRIPE_TEST_PRICE: 'price_new', STRIPE_TEST_OLD_PRICES: 'price_older,price_demo' })
  const other = f.event(now() - 5)
  other.data.object.metadata = {}
  assert.equal(await f.post(other), 200)
  assert.equal((await f.status()).plan, 'free')
  other.data.object.metadata = { perch_account: 'bad' }
  assert.equal(await f.post(other), 400)
  assert.equal(await f.post(f.event(now() - 4, 'active', 'price_gone')), 200)
  assert.equal((await f.status()).plan, 'free')
  assert.equal(await f.post(f.event(now() - 3)), 200)
  assert.equal((await f.status()).plan, 'plus_test')
})

test('relay access ends with the plan, and Stripe is asked to send the event again until it has', async t => {
  const revoked = []
  let works = false
  const f = await fixture({ PUBLIC_RELAY: 'on' }, req => {
    const user = /credentials\/([^/]+)\/revoke$/.exec(req.url)?.[1]
    if (!user || req.method !== 'POST') return Response.error()
    revoked.push(decodeURIComponent(user))
    return new MiniflareResponse(null, { status: works ? 204 : 500 })
  }, 'user:1')
  const s = await setup(t, {}, f)
  const at = now() - 5
  assert.equal(await s.post(s.event(at)), 200)
  await s.joinRole('camera')
  await (await s.joinRole('viewer')).next
  const ended = s.event(at + 1, 'canceled')
  assert.equal(await s.post(ended), 503)
  assert.equal((await s.status()).plan, 'free')
  works = true
  assert.equal(await s.post(ended), 200)
  assert.equal(await s.post(ended), 200)
  assert.deepEqual(revoked, ['user:1', 'user:1'])
})

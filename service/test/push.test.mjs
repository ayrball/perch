import { test } from 'node:test'
import assert from 'node:assert/strict'
import { Response } from 'miniflare'
import { pushFixture } from './push-local.mjs'

const viewer = { device: 'viewer_1', token: 'test:android-token_1' }

async function setup(t, ...options) {
  const { f, assertions, messages } = await pushFixture(...options)
  t.after(() => f.worker.dispose())
  const owner = await f.token('owner')
  const other = await f.token('other')
  const post = async (action, body = {}, jwt = owner) => {
    const res = await fetch(new URL('/v1/push/' + action, f.base), {
      method: 'POST', body: JSON.stringify(body),
      headers: { Authorization: 'Bearer ' + jwt, 'Content-Type': 'application/json' },
    })
    const result = await res.json()
    if (res.ok) assert.deepEqual(result, { ok: true })
    else assert.deepEqual(Object.keys(result), ['error'])
    assert.ok(!JSON.stringify(result).includes(viewer.token))
    return res.status
  }
  return { post, other, messages, assertions, owner, f }
}

test('private mode has no push routes and disabled mode still permits removal', async t => {
  const privateMode = await setup(t, { ACCESS_MODE: 'private' })
  assert.equal(await privateMode.post('register', viewer), 404)
  const off = await setup(t, { FCM_ENABLED: 'off' })
  assert.equal(await off.post('register', viewer), 503)
  assert.equal(await off.post('wake'), 503)
  assert.equal(await off.post('remove', { device: viewer.device }), 200)
  assert.equal(off.assertions.length, 0)
  const missing = await setup(t, { FCM_PRIVATE_KEY: '' })
  assert.equal(await missing.post('register', viewer), 503)
})

test('every route requires Auth0 and rejects extra payload or targeting fields', async t => {
  const { post, f, assertions } = await setup(t)
  for (const action of ['register', 'remove', 'wake']) {
    assert.equal(await post(action, {}, 'invalid'), 401)
    assert.equal(await post(action, {}, await f.token('bad', { scope: 'openid' })), 401)
  }
  for (const input of [null, [], 'wake', { account: 'other' }, { room: 'x' }, { token: viewer.token }, { '': 1 }])
    assert.equal(await post('wake', input), 400)
  for (const input of [{}, { ...viewer, device: '' }, { ...viewer, token: 'a b' },
    { ...viewer, token: 't'.repeat(5000) }, { ...viewer, account: 'other' }])
    assert.equal(await post('register', input), 400)
  assert.equal(await post('remove', viewer), 400)
  assert.equal(assertions.length, 0)
})

test('same-account wake uses a signed Google assertion and sends only generic data', async t => {
  const { post, other, messages, assertions } = await setup(t)
  assert.equal(await post('register', viewer), 200)
  assert.equal(await post('register', viewer), 200)
  assert.equal(await post('wake', {}, other), 200)
  assert.equal(await post('remove', { device: viewer.device }, other), 200)
  assert.equal(assertions.length, 0)
  assert.equal(await post('wake'), 200)
  assert.equal(await post('wake'), 200)
  assert.equal(assertions.length, 1)
  assert.equal(assertions[0].grant, 'urn:ietf:params:oauth:grant-type:jwt-bearer')
  assert.equal(assertions[0].scope, 'https://www.googleapis.com/auth/firebase.messaging')
  assert.equal(assertions[0].exp - assertions[0].iat, 3600)
  const expected = { message: { token: viewer.token, data: { perch: 'wake' }, android: { ttl: '90s' } } }
  assert.deepEqual(messages, [expected, expected])
  for (let i = 0; i < 2; i++) assert.equal(await post('remove', { device: viewer.device }), 200)
  assert.equal(await post('wake'), 200)
  assert.equal(messages.length, 2)
})

test('rotation, account switch and device changes cannot leave duplicate destinations', async t => {
  const { post, other, messages } = await setup(t)
  const rotated = { ...viewer, token: 'token-new' }
  assert.equal(await post('register', viewer), 200)
  assert.equal(await post('register', rotated), 200)
  assert.equal(await post('wake'), 200)
  assert.equal(await post('register', rotated, other), 200)
  assert.equal(await post('register', { ...rotated, device: 'new' }, other), 200)
  assert.equal(await post('wake'), 200)
  assert.equal(messages.length, 1)
  assert.equal(await post('wake', {}, other), 200)
  assert.deepEqual(messages.map(m => m.message.token), ['token-new', 'token-new'])
})

test('device and wake limits hold under concurrency and never block removal', async t => {
  const { post, other, messages } = await setup(t)
  const devices = await Promise.all(Array.from({ length: 9 }, (_, i) =>
    post('register', { device: 'd' + i, token: 't' + i })))
  assert.equal(devices.filter(status => status === 200).length, 8)
  assert.equal(devices.filter(status => status === 429).length, 1)
  const wakes = await Promise.all(Array.from({ length: 11 }, () => post('wake')))
  const accepted = wakes.filter(s => s === 200).length
  // This batch can straddle a minute boundary.
  assert.ok(accepted >= 5 && accepted <= 10)
  assert.equal(wakes.filter(s => s === 429).length, 11 - accepted)
  assert.equal(messages.length, 8 * accepted)
  assert.equal(await post('register', viewer, other), 200)
  assert.equal(await post('wake', {}, other), 200)
  assert.equal(await post('remove', { device: 'd' + devices.indexOf(200) }), 200)
  assert.equal(await post('register', viewer), 200)
})

test('provider failures stay private and only UNREGISTERED deletes the token', async t => {
  const { post, messages, assertions } = await setup(t, {}, n => {
    if (n <= 2) return Response.json({ error: viewer.token }, { status: n === 1 ? 401 : 503 })
    return Response.json({ error: { details: [{
      '@type': 'type.googleapis.com/google.firebase.fcm.v1.FcmError', errorCode: 'UNREGISTERED',
    }] } }, { status: 404 })
  })
  assert.equal(await post('register', viewer), 200)
  assert.equal(await post('wake'), 503)
  assert.equal(await post('wake'), 503)
  assert.equal(await post('wake'), 200)
  assert.equal(await post('wake'), 200)
  assert.equal(messages.length, 3)
  assert.equal(assertions.length, 2)
})

test('daily registration budget is per account and never prevents unsubscribe', async t => {
  const { post, other, messages } = await setup(t)
  for (let i = 0; i < 60; i++) assert.equal(await post('register', viewer), 200)
  assert.equal(await post('register', viewer), 429)
  assert.equal(await post('remove', { device: viewer.device }), 200)
  assert.equal(await post('wake'), 200)
  assert.equal(messages.length, 0)
  assert.equal(await post('register', viewer, other), 200)
})

test('malformed signing key returns a generic error without contacting Google', async t => {
  const { post, assertions, messages } = await setup(t, { FCM_PRIVATE_KEY: 'invalid' })
  assert.equal(await post('register', viewer), 200)
  assert.equal(await post('wake'), 503)
  assert.equal(assertions.length, 0)
  assert.equal(messages.length, 0)
})

test('a login change during Google authorization cancels the old wake and stale removal', async t => {
  const started = Promise.withResolvers()
  const resume = Promise.withResolvers()
  const { post, other, messages } = await setup(t, {}, undefined, async () => {
    started.resolve()
    await resume.promise
  })
  assert.equal(await post('register', viewer), 200)
  const pending = post('wake')
  await started.promise
  try {
    assert.equal(await post('register', viewer, other), 200)
    assert.equal(await post('remove', { device: viewer.device }), 200)
  } finally {
    resume.resolve()
  }
  assert.equal(await pending, 200)
  assert.equal(messages.length, 0)
  assert.equal(await post('wake', {}, other), 200)
  assert.equal(messages.length, 1)
})

test('a delayed UNREGISTERED response cannot delete the new login', async t => {
  const started = Promise.withResolvers()
  const resume = Promise.withResolvers()
  const { post, other, messages } = await setup(t, {}, async n => {
    if (n > 1) return Response.json({ name: 'mock' })
    started.resolve()
    await resume.promise
    return Response.json({ error: { details: [{
      '@type': 'type.googleapis.com/google.firebase.fcm.v1.FcmError', errorCode: 'UNREGISTERED',
    }] } }, { status: 404 })
  })
  assert.equal(await post('register', viewer), 200)
  const pending = post('wake')
  await started.promise
  try {
    assert.equal(await post('register', viewer, other), 200)
  } finally {
    resume.resolve()
  }
  assert.equal(await pending, 200)
  assert.equal(await post('wake', {}, other), 200)
  assert.equal(messages.length, 2)
})

const event = { eventId: '688f7e60-79ce-40b5-9616-7c2e82e1d883' }

test('UUID retries share one send per account and never pass event IDs to Firebase', async t => {
  const { post, messages, other } = await setup(t)
  for (const body of [{ eventId: 'not-a-uuid' }, { eventId: 7 }, { eventId: null }, { ...event, room: 'x' }])
    assert.equal(await post('wake', body), 400)
  assert.equal(await post('register', viewer), 200)
  const results = await Promise.all(Array.from({ length: 8 }, () => post('wake', event)))
  assert.deepEqual(results, Array(8).fill(200))
  assert.equal(await post('wake', { eventId: event.eventId.toUpperCase() }), 200)
  assert.equal(messages.length, 1)
  assert.deepEqual(messages[0].message, {
    token: viewer.token, data: { perch: 'wake' }, android: { ttl: '90s' },
  })
  assert.equal(await post('register', { device: 'other', token: 'other-token' }, other), 200)
  assert.equal(await post('wake', event, other), 200)
  assert.equal(messages.length, 2)
  assert.equal(messages[1].message.token, 'other-token')
})

test('partial retries reach only failed devices, including after unchanged registration renewals', async t => {
  const { post, messages } = await setup(t, {}, n =>
    n === 1 ? Response.json({}, { status: 503 }) : Response.json({ name: 'mock' }))
  const second = { device: 'viewer_2', token: 'mock-second' }
  for (const registration of [viewer, second]) assert.equal(await post('register', registration), 200)
  assert.equal(await post('wake', event), 503)
  assert.equal(messages.length, 2)
  assert.notEqual(messages[0].message.token, messages[1].message.token)
  for (const registration of [viewer, second, { device: 'third', token: 'third' }])
    assert.equal(await post('register', registration), 200)
  assert.equal(await post('wake', event), 200)
  assert.equal(await post('wake', event), 200)
  assert.equal(messages.length, 3)
  assert.equal(messages[2].message.token, messages[0].message.token)
})

test('renewal during an active wake preserves the registration and delivers once', async t => {
  const started = Promise.withResolvers()
  const resume = Promise.withResolvers()
  const { post, messages } = await setup(t, {}, undefined, async () => {
    started.resolve()
    await resume.promise
  })
  assert.equal(await post('register', viewer), 200)
  const pending = post('wake', event)
  await started.promise
  try {
    assert.equal(await post('register', viewer), 200)
  } finally {
    resume.resolve()
  }
  assert.equal(await pending, 200)
  assert.equal(await post('wake', event), 200)
  assert.equal(messages.length, 1)
})

test('failed wakes do not follow replacement devices or switched accounts', async t => {
  const { post, messages, other } = await setup(t, {}, n =>
    n === 1 ? Response.json({}, { status: 503 }) : Response.json({ name: 'mock' }))
  assert.equal(await post('register', viewer), 200)
  assert.equal(await post('wake', event), 503)
  assert.equal(await post('register', viewer, other), 200)
  assert.equal(await post('register', { ...viewer, token: 'replacement' }), 200)
  assert.equal(await post('wake', event), 200)
  assert.equal(messages.length, 1)
  assert.equal(await post('wake', event, other), 200)
  assert.equal(messages.length, 2)
})

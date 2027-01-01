import assert from 'node:assert/strict'
import { createHmac } from 'node:crypto'
import { test } from 'node:test'
import { fixture } from './local.mjs'

test('checkout requires a verified account and an explicit test key', async t => {
  const f = await fixture()
  t.after(() => f.worker.dispose())
  const request = token => fetch(new URL('/v1/checkout', f.base), {
    method: 'POST', headers: { Authorization: 'Bearer ' + token },
  })
  assert.equal((await request('invalid')).status, 401)
  assert.equal((await request(await f.token('owner'))).status, 503)
})

test('checkout binds the account and price on the server', async t => {
  let params
  const f = await fixture({ STRIPE_TEST_SECRET_KEY: 'sk_test_fixture', CHECKOUT_ORIGIN: 'https://viewer.invalid' }, async req => {
    if (req.url !== 'https://api.stripe.com/v1/checkout/sessions') return Response.error()
    params = new URLSearchParams(await req.text())
    return Response.json({ url: 'https://checkout.stripe.com/example', livemode: false })
  })
  t.after(() => f.worker.dispose())
  const jwt = await f.token('owner')
  const { accountId } = await (await f.api(jwt)).json()
  const res = await fetch(new URL('/v1/checkout', f.base), {
    method: 'POST', headers: { Authorization: 'Bearer ' + jwt }, body: '{"price":"wrong","accountId":"other"}',
  })
  assert.equal(res.status, 201)
  assert.equal(params.get('subscription_data[metadata][perch_account]'), accountId)
  assert.equal(params.get('line_items[0][price]'), 'price_demo')
  assert.equal(params.get('success_url'), 'https://viewer.invalid/?checkout=return')
})

test('one checkout page at a time, none while a payment is late, and a page to cancel', async t => {
  const calls = []
  let fails = true
  const f = await fixture({ STRIPE_TEST_SECRET_KEY: 'sk_test_fixture', CHECKOUT_ORIGIN: 'https://viewer.invalid' }, async req => {
    calls.push({ url: req.url, key: req.headers.get('Idempotency-Key'), params: new URLSearchParams(await req.text()) })
    if (req.url.endsWith('/billing_portal/sessions')) return Response.json({ url: 'https://billing.stripe.com/p/1', livemode: false })
    if (fails) return Response.json({ error: { message: 'down' } }, { status: 500 })
    return Response.json({ url: 'https://checkout.stripe.com/' + calls.length, livemode: false })
  })
  t.after(() => f.worker.dispose())
  const jwt = await f.token('owner')
  const account = async () => (await f.api(jwt)).json()
  const open = async path => {
    const res = await fetch(new URL('/v1/' + path, f.base), { method: 'POST', headers: { Authorization: 'Bearer ' + jwt }, body: '{}' })
    return [res.status, (await res.json()).url]
  }
  const { accountId, checkout, manage } = await account()
  assert.deepEqual([checkout, manage], [true, false])
  assert.equal((await open('portal'))[0], 404)
  assert.equal((await open('checkout'))[0], 502)
  fails = false
  const first = await open('checkout')
  assert.equal(first[0], 201)
  assert.deepEqual(await open('checkout'), first)
  assert.equal(calls.length, 2)
  assert.notEqual(calls[0].key, calls[1].key)
  assert.ok(Number(calls[1].params.get('expires_at')) >= Date.now() / 1000 + 1800)

  const now = Math.floor(Date.now() / 1000)
  const send = async (created, status) => {
    const body = JSON.stringify({ object: 'event', type: 'customer.subscription.updated', created, id: 'evt_' + created, livemode: false,
      data: { object: { id: 'sub_1', object: 'subscription', customer: 'cus_1', livemode: false, status, metadata: { perch_account: accountId },
        items: { data: [{ current_period_end: now + 3600, price: { id: 'price_demo', livemode: false } }] } } } })
    const mac = createHmac('sha256', f.secret).update(now + '.' + body).digest('hex')
    return (await fetch(new URL('/v1/stripe/webhook', f.base), { method: 'POST', body, headers: { 'Stripe-Signature': `t=${now},v1=${mac}` } })).status
  }
  for (const [at, status, plan] of [[now - 9, 'active', 'plus_test'], [now - 8, 'past_due', 'free']]) {
    assert.equal(await send(at, status), 200)
    const state = await account()
    assert.deepEqual([state.plan, state.subscribed, state.checkout, state.manage], [plan, true, false, true])
    assert.equal((await open('checkout'))[0], 409)
  }
  assert.deepEqual(await open('portal'), [201, 'https://billing.stripe.com/p/1'])
  assert.equal(calls.at(-1).params.get('customer'), 'cus_1')
  assert.equal(await send(now - 7, 'canceled'), 200)
  const again = await open('checkout')
  assert.equal(again[0], 201)
  assert.notEqual(again[1], first[1])
})

test('two checkout requests at the same moment never make two pages', async t => {
  const keys = new Set()
  const f = await fixture({ STRIPE_TEST_SECRET_KEY: 'sk_test_fixture', CHECKOUT_ORIGIN: 'https://viewer.invalid' }, async req => {
    const key = req.headers.get('Idempotency-Key')
    if (keys.has(key)) return Response.json({ error: { type: 'idempotency_error', code: 'idempotency_key_in_use' } }, { status: 409 })
    keys.add(key)
    await new Promise(done => setTimeout(done, 300))
    return Response.json({ url: 'https://checkout.stripe.com/' + keys.size, livemode: false })
  })
  t.after(() => f.worker.dispose())
  const jwt = await f.token('owner')
  const open = async () => (await fetch(new URL('/v1/checkout', f.base), { method: 'POST', headers: { Authorization: 'Bearer ' + jwt }, body: '{}' })).status
  assert.deepEqual((await Promise.all([open(), open()])).sort(), [201, 502])
  assert.equal(await open(), 201)
  assert.equal(keys.size, 1)
})

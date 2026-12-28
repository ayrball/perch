import assert from 'node:assert/strict'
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

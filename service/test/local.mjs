// A fresh local Worker with ephemeral storage. Never loads Wrangler secrets or contacts providers.
import { build } from 'esbuild'
import { convertV4MiniflareOptions, Miniflare, Response } from 'miniflare'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createHash, randomBytes } from 'node:crypto'
import { exportJWK, generateKeyPair, SignJWT } from 'jose'

const config = JSON.parse(readFileSync('wrangler.jsonc', 'utf8').replace(/^\s*\/\/.*$/gm, ''))
const bundle = await build({
  entryPoints: [config.main], bundle: true, write: false, format: 'esm',
  conditions: ['workerd'], external: ['cloudflare:*'],
})
export function runtime(bindings, outboundService = () => Response.error(), assets = false) {
  const durableObjects = Object.fromEntries(config.durable_objects.bindings.map(b =>
    [b.name, { className: b.class_name, useSQLite: true }]))
  const ratelimits = Object.fromEntries(config.ratelimits.map(({ name, ...rate }) => [name, rate]))
  const options = convertV4MiniflareOptions({
    cf: false, host: '127.0.0.1', port: 0,
    workers: [{
      name: 'perch', modules: true, script: bundle.outputFiles[0].text,
      compatibilityDate: config.compatibility_date, durableObjects, ratelimits, bindings, outboundService,
    }],
  })
  if (assets) options.workers[0].config.assets = { directory: resolve(config.assets.directory), hasUserWorker: true }
  return new Miniflare(options)
}

export function newRoom() {
  const key = randomBytes(32)
  return { key: key.toString('hex'), room: createHash('sha256').update(key).digest('hex') }
}

export async function fixture(overrides = {}, provider, username) {
  const { publicKey, privateKey } = await generateKeyPair('RS256')
  const jwk = { ...await exportJWK(publicKey), kid: 'fixture', alg: 'RS256' }
  const issuer = 'https://login.invalid/'
  const secret = 'whsec_' + randomBytes(24).toString('hex')
  const grants = []
  const worker = runtime({
    ACCESS_MODE: 'public', AUTH0_ISSUER: issuer, AUTH0_AUDIENCE: 'perch-api', AUTH0_CLIENT_IDS: 'native,web',
    STRIPE_TEST_PRICE: 'price_demo', STRIPE_TEST_WEBHOOK_SECRET: secret,
    RELAY: 'on', TURN_KEY_ID: 'fixture', TURN_KEY_API_TOKEN: 'fixture',
    TEST_ICE_SERVERS: '[{"urls":["turn:forbidden"]}]', ...overrides,
  }, async request => {
    if (request.url === issuer + '.well-known/jwks.json') return Response.json({ keys: [jwk] })
    if (request.url === 'https://rtc.live.cloudflare.com/v1/turn/keys/fixture/credentials/generate-ice-servers') {
      grants.push(await request.json())
      return Response.json({ iceServers: [{ urls: ['turn:fixture:3478?transport=udp'], credential: 'fake', ...(username && { username }) }] })
    }
    return provider ? provider(request) : Response.error()
  })
  const base = await worker.ready
  function token(sub, extra = {}, key = privateKey) {
    const now = Math.floor(Date.now() / 1000)
    return new SignJWT({ iss: issuer, sub, aud: 'perch-api', azp: 'native', scope: 'perch:connect',
      exp: now + 900, iat: now, ...extra }).setProtectedHeader({ alg: 'RS256', kid: 'fixture' }).sign(key)
  }
  const api = (jwt, body) => fetch(new URL(body ? '/v1/tickets' : '/v1/account', base), {
    headers: { Authorization: 'Bearer ' + jwt, 'Content-Type': 'application/json' },
    ...(body && { method: 'POST', body: JSON.stringify(body) }),
  })
  async function ticket(jwt, { room }, role) {
    const res = await api(jwt, { room, role })
    if (res.status !== 201) throw new Error('ticket status ' + res.status)
    return (await res.json()).ticket
  }
  function join({ room, key }, role, ticket) {
    const protocols = ['perch1', 'key.' + key]
    if (ticket) protocols.push('ticket.' + ticket)
    const ws = new WebSocket('ws://' + base.host + '/v1/rooms/' + room + '/' + role, protocols)
    const opened = new Promise((resolve, reject) => {
      ws.onopen = resolve
      ws.onerror = () => reject(new Error('refused'))
    })
    const next = new Promise(resolve => { ws.onmessage = e => resolve(JSON.parse(e.data)) })
    return { ws, opened, next }
  }
  return { worker, secret, grants, base, token, api, ticket, join }
}

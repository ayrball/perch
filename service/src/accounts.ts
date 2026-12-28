import { pushRequest, pushRoutes, type PushConfig } from './push'
import { DurableObject } from 'cloudflare:workers'
import { createRemoteJWKSet, jwtVerify } from 'jose'
import Stripe from 'stripe'
import type { Env } from './index'

export interface AccountConfig extends PushConfig {
  ACCOUNTS: DurableObjectNamespace<Account>
  ACCESS_MODE?: string
  AUTH0_ISSUER?: string
  AUTH0_AUDIENCE?: string
  AUTH0_CLIENT_IDS?: string
  STRIPE_TEST_WEBHOOK_SECRET?: string
  STRIPE_TEST_PRICE?: string
  STRIPE_TEST_SECRET_KEY?: string
  CHECKOUT_ORIGIN?: string
  PUBLIC_RELAY?: string
}

const DAY = 86400_000
const FREE = { tickets: 60, relayGrants: 0 }
const PLUS = { tickets: 600, relayGrants: 48 }
const GLOBAL_GRANTS = 500
const HASH = /^[a-f0-9]{64}$/
const ACCOUNT = '/v1/account'
const TICKETS = '/v1/tickets'
export const WEBHOOK = '/v1/stripe/webhook'
const CHECKOUT = '/v1/checkout'
export const accountRoutes = [ACCOUNT, TICKETS, CHECKOUT, WEBHOOK, ...pushRoutes]

function billing(env: Env) {
  return env.STRIPE_TEST_SECRET_KEY?.startsWith('sk_test_') &&
    env.STRIPE_TEST_PRICE?.startsWith('price_') &&
    env.STRIPE_TEST_WEBHOOK_SECRET?.startsWith('whsec_') &&
    /^https:\/\/[a-z0-9.-]+$/.test(env.CHECKOUT_ORIGIN ?? '') === true
}

async function checkout(env: Env, accountId: string) {
  if (!billing(env)) return reply(503, { error: 'Test checkout is disabled' })
  const stripe = new Stripe(env.STRIPE_TEST_SECRET_KEY!, {
    httpClient: Stripe.createFetchHttpClient(), maxNetworkRetries: 0, timeout: 8000,
  })
  try {
    // Only the authenticated account and the operator's test price can receive the entitlement.
    const session = await stripe.checkout.sessions.create({
      mode: 'subscription',
      line_items: [{ price: env.STRIPE_TEST_PRICE!, quantity: 1 }],
      subscription_data: { metadata: { perch_account: accountId } },
      success_url: env.CHECKOUT_ORIGIN + '/?checkout=return',
      cancel_url: env.CHECKOUT_ORIGIN + '/',
    }, { idempotencyKey: 'perch-' + accountId + '-' + Math.floor(Date.now() / 1800000) })
    if (session.livemode === false && session.url?.startsWith('https://checkout.stripe.com/')) {
      return reply(201, { url: session.url })
    }
  } catch { /* Never return provider details to the client. */ }
  return reply(502, { error: 'Test checkout unavailable' })
}
const reply = (status: number, body: object) =>
  Response.json(body, { status, headers: { 'Cache-Control': 'no-store' } })

interface Subscription {
  id: string
  created: number
  event: string
  until: number
  price: string
  deleted: boolean
}
interface Ticket {
  nonce: string
  room: string
  role: string
  expiresAt: number
}

/** SQLite-backed synchronous operations run without interleaving other requests. */
export class Account extends DurableObject<Env> {
  private get store() { return this.ctx.storage.kv }

  private usage() {
    const day = Math.floor(Date.now() / DAY)
    const saved = this.store.get<{ day: number; tickets: number; relayGrants: number }>('usage')
    return saved?.day === day ? saved : { day, tickets: 0, relayGrants: 0 }
  }

  private migrateSubscription() {
    const old = this.store.get<Subscription>('subscription')
    if (!old) return
    this.store.put('sub:' + old.id, old)
    this.store.delete('subscription')
  }

  status() {
    this.migrateSubscription()
    let until = 0
    if (this.env.STRIPE_TEST_WEBHOOK_SECRET?.startsWith('whsec_')) {
      for (const [, sub] of this.store.list<Subscription>({ prefix: 'sub:' })) {
        if (sub.price === this.env.STRIPE_TEST_PRICE && !sub.deleted) until = Math.max(until, sub.until)
      }
    }
    const active = until > Date.now()
    const { day, tickets, relayGrants } = this.usage()
    return {
      plan: active ? 'plus_test' : 'free', expiresAt: active ? until : null,
      limits: active ? PLUS : FREE, usage: { tickets, relayGrants }, resetsAt: (day + 1) * DAY,
    }
  }

  private pending() {
    return (this.store.get<Ticket[]>('pending') ?? []).filter(t => t.expiresAt > Date.now())
  }

  issue(room: string, role: string, tokenExpiry: number) {
    const usage = this.usage()
    const pending = this.pending()
    if (usage.tickets >= this.status().limits.tickets || pending.length >= 16) return null
    const ticket = { nonce: crypto.randomUUID(), room, role, expiresAt: Math.min(Date.now() + 30_000, tokenExpiry) }
    this.store.put('pending', [...pending, ticket])
    this.store.put('usage', { ...usage, tickets: usage.tickets + 1 })
    return ticket
  }

  consume(nonce: string, room: string, role: string) {
    const pending = this.pending()
    const index = pending.findIndex(t => t.nonce === nonce && t.room === room && t.role === role)
    if (index < 0) return false
    pending.splice(index, 1)
    this.store.put('pending', pending)
    return true
  }

  reserveRelay(global: boolean) {
    const usage = this.usage()
    const limit = global ? GLOBAL_GRANTS : this.status().limits.relayGrants
    if (usage.relayGrants >= limit) return false
    this.store.put('usage', { ...usage, relayGrants: usage.relayGrants + 1 })
    return true
  }

  update(next: Subscription) {
    this.migrateSubscription()
    const key = 'sub:' + next.id
    const prev = this.store.get<Subscription>(key)
    if (prev) {
      if (prev.event === next.event || prev.created > next.created) return
      if (prev.deleted) return
      // Stripe timestamps have second precision. A revocation wins a tie.
      if (prev.created === next.created && !next.deleted && next.until >= prev.until) return
    }
    this.store.put(key, next)
  }
}

const account = (env: Env, id: string) => env.ACCOUNTS.get(env.ACCOUNTS.idFromName(id))
let jwks: ReturnType<typeof createRemoteJWKSet> | undefined
let cachedIssuer = ''

async function identity(request: Request, env: Env) {
  const issuer = env.AUTH0_ISSUER!
  if (!jwks || cachedIssuer !== issuer) {
    jwks = createRemoteJWKSet(new URL('.well-known/jwks.json', issuer), { timeoutDuration: 3000 })
    cachedIssuer = issuer
  }
  const token = /^Bearer (\S+)$/i.exec(request.headers.get('Authorization') ?? '')?.[1]
  if (!token || token.length > 8192) return
  const { payload } = await jwtVerify(token, jwks, {
    issuer, audience: env.AUTH0_AUDIENCE!, algorithms: ['RS256'],
    requiredClaims: ['exp', 'iat', 'sub', 'azp'], maxTokenAge: '1h',
  })
  if (typeof payload.sub !== 'string' || !payload.sub || payload.sub.endsWith('@clients') ||
      typeof payload.azp !== 'string' || !payload.azp || !env.AUTH0_CLIENT_IDS!.split(',').includes(payload.azp) ||
      typeof payload.scope !== 'string' || !payload.scope.split(' ').includes('perch:connect')) return
  const bytes = new TextEncoder().encode(JSON.stringify([issuer, payload.sub]))
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
  const id = Array.from(digest, b => b.toString(16).padStart(2, '0')).join('')
  return { id, expiry: Math.min(payload.exp!, payload.iat! + 3600) * 1000 }
}

async function readBody(request: Request, limit: number) {
  const reader = request.body?.getReader()
  if (!reader) return ''
  const decoder = new TextDecoder('utf-8', { fatal: true })
  let body = ''
  while (true) {
    const { value, done } = await reader.read()
    if (done) return body + decoder.decode()
    limit -= value.length
    if (limit < 0) {
      await reader.cancel()
      throw new Error('Body too large')
    }
    body += decoder.decode(value, { stream: true })
  }
}

function configured(env: Env) {
  return /^https:\/\/[a-z0-9.-]+\/$/.test(env.AUTH0_ISSUER ?? '') && env.AUTH0_AUDIENCE &&
    env.AUTH0_CLIENT_IDS && !env.AUTH0_CLIENT_IDS.split(',').includes(env.AUTH0_AUDIENCE)
}

export async function accountRequest(request: Request, env: Env, path: string) {
  if (request.method !== (path === ACCOUNT ? 'GET' : 'POST')) return reply(405, { error: 'Wrong method' })
  if (path === WEBHOOK) return webhook(request, env)
  if (!configured(env)) {
    return reply(503, { error: 'Accounts unavailable' })
  }
  const user = await identity(request, env).catch(() => undefined)
  if (!user) return reply(401, { error: 'Access token required' })
  const stub = account(env, user.id)
  if (path === ACCOUNT) return reply(200, { accountId: user.id, checkout: !!billing(env), ...await stub.status() })
  if (path === CHECKOUT) {
    if ((await stub.status()).plan !== 'free') return reply(409, { error: 'Already subscribed' })
    return checkout(env, user.id)
  }

  const push = pushRoutes.includes(path)
  let body
  try { body = JSON.parse(await readBody(request, push ? 4608 : 1024)) } catch { /* invalid body */ }
  if (push) return pushRequest(env, user.id, path, body)
  if (typeof body?.room !== 'string' || !HASH.test(body.room) || !['camera', 'viewer'].includes(body.role))
    return reply(400, { error: 'Invalid room or role' })
  const ticket = await stub.issue(body.room, body.role, user.expiry)
  if (!ticket) return reply(429, { error: 'Ticket limit reached' })
  return reply(201, { ticket: user.id + '.' + ticket.nonce, expiresAt: ticket.expiresAt })
}

export async function redeem(env: Env, protocols: string, room: string, role: string) {
  const match = /(?:^|,)\s*ticket\.([a-f0-9]{64})\.([a-f0-9-]{36})\s*(?:,|$)/.exec(protocols)
  if (configured(env) && match && await account(env, match[1]!).consume(match[2]!, room, role)) return match[1]
}

export async function relayAllowed(env: Env, id: string) {
  return !!configured(env) && env.ACCESS_MODE === 'public' && env.RELAY === 'on' && env.PUBLIC_RELAY === 'on'
    && HASH.test(id) && await account(env, id).reserveRelay(false)
    && await account(env, 'global').reserveRelay(true)
}

async function webhook(request: Request, env: Env) {
  const secret = env.STRIPE_TEST_WEBHOOK_SECRET
  const price = env.STRIPE_TEST_PRICE
  if (!secret?.startsWith('whsec_') || !price?.startsWith('price_')) return reply(503, { error: 'Billing disabled' })
  let event: Stripe.Event
  try {
    const sig = request.headers.get('Stripe-Signature') ?? ''
    if (sig.split(',').filter(part => part.startsWith('t=')).length !== 1) throw new Error()
    const time = Number(/(?:^|,)t=(\d+)(?:,|$)/.exec(sig)?.[1])
    if (!Number.isSafeInteger(time) || Math.abs(Date.now() / 1000 - time) > 300) throw new Error()
    event = await Stripe.webhooks.constructEventAsync(await readBody(request, 128 * 1024), sig, secret,
      300, Stripe.createSubtleCryptoProvider())
  } catch {
    return reply(400, { error: 'Invalid event' })
  }
  const invalid = () => reply(400, { error: 'Invalid test subscription' })
  if (event?.object !== 'event' || event.livemode !== false || event.account ||
      !Number.isSafeInteger(event.created) || event.created <= 0 || event.created > Date.now() / 1000 + 300 ||
      typeof event.id !== 'string' || !event.id.startsWith('evt_')) return invalid()
  if (event.type !== 'customer.subscription.created' && event.type !== 'customer.subscription.updated' &&
      event.type !== 'customer.subscription.deleted' && event.type !== 'customer.subscription.paused' &&
      event.type !== 'customer.subscription.resumed') return reply(200, { ignored: true })
  const sub = event.data?.object
  const id = sub?.metadata?.perch_account
  if (sub?.object !== 'subscription' || sub.livemode !== false || typeof sub.id !== 'string' || !sub.id.startsWith('sub_') ||
      typeof id !== 'string' || !HASH.test(id)) return invalid()
  const deleted = event.type === 'customer.subscription.deleted'
  const item = Array.isArray(sub.items?.data)
    ? sub.items.data.find(i => i?.price?.id === price && i.price.livemode === false) : undefined
  const until = item?.current_period_end
  const grant = !deleted && event.type !== 'customer.subscription.paused' && sub.status === 'active' &&
    !sub.pause_collection && until && Number.isSafeInteger(until * 1000) && until > event.created
  await account(env, id).update({
    id: sub.id, created: event.created, event: event.id, price, deleted, until: grant ? until * 1000 : 0,
  })
  return reply(200, { received: true })
}

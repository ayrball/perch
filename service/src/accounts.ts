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
  /** Earlier prices, separated by commas. Their subscribers keep the plan after a price change. */
  STRIPE_TEST_OLD_PRICES?: string
  STRIPE_TEST_SECRET_KEY?: string
  CHECKOUT_ORIGIN?: string
  PUBLIC_RELAY?: string
}

const DAY = 86400_000
// Cameras have tickets of their own, so waiting viewers can never keep a camera offline.
// Their family rooms are counted apart, so trouble in one never closes the owner's own way in.
const FREE = { tickets: 60, cameraTickets: 240, familyTickets: 240, relayGrants: 0 }
const PLUS = { tickets: 600, cameraTickets: 960, familyTickets: 960, relayGrants: 48 }
const GLOBAL_GRANTS = 500
const HASH = /^[a-f0-9]{64}$/
const ACCOUNT = '/v1/account'
const TICKETS = '/v1/tickets'
export const WEBHOOK = '/v1/stripe/webhook'
const CHECKOUT = '/v1/checkout'
const PORTAL = '/v1/portal'
/** Stripe accepts 30 minutes or more. */
const CHECKOUT_SECONDS = 31 * 60
export const accountRoutes = [ACCOUNT, TICKETS, CHECKOUT, PORTAL, WEBHOOK, ...pushRoutes]

function billing(env: Env) {
  return env.STRIPE_TEST_SECRET_KEY?.startsWith('sk_test_') &&
    env.STRIPE_TEST_PRICE?.startsWith('price_') &&
    env.STRIPE_TEST_WEBHOOK_SECRET?.startsWith('whsec_') &&
    /^https:\/\/[a-z0-9.-]+$/.test(env.CHECKOUT_ORIGIN ?? '') === true
}

const prices = (env: Env) =>
  [env.STRIPE_TEST_PRICE, ...(env.STRIPE_TEST_OLD_PRICES ?? '').split(',')].filter(price => price?.startsWith('price_'))

const stripeFor = (env: Env) => new Stripe(env.STRIPE_TEST_SECRET_KEY!, {
  httpClient: Stripe.createFetchHttpClient(), maxNetworkRetries: 0, timeout: 8000,
})

async function checkout(env: Env, accountId: string) {
  if (!billing(env)) return reply(503, { error: 'Test checkout is disabled' })
  const stub = account(env, accountId)
  const slot = await stub.checkoutSlot()
  if (!slot) return reply(409, { error: 'Already subscribed' })
  if (slot.url) return reply(201, { url: slot.url })
  const stripe = stripeFor(env)
  try {
    // Only the authenticated account and the operator's test price can receive the entitlement.
    const session = await stripe.checkout.sessions.create({
      mode: 'subscription',
      line_items: [{ price: env.STRIPE_TEST_PRICE!, quantity: 1 }],
      subscription_data: { metadata: { perch_account: accountId } },
      success_url: env.CHECKOUT_ORIGIN + '/?checkout=return',
      cancel_url: env.CHECKOUT_ORIGIN + '/',
      expires_at: slot.expires,
    }, { idempotencyKey: slot.key })
    if (session.livemode === false && session.url?.startsWith('https://checkout.stripe.com/')) {
      await stub.checkoutOpened(slot.key, session.url)
      return reply(201, { url: session.url })
    }
  } catch (error) {
    // Never return provider details to the client. Another request opens this page right now.
    if (error instanceof Stripe.errors.StripeError && error.statusCode === 409) return reply(502, { error: 'Test checkout unavailable' })
  }
  // Stripe repeats a failure for the same key, so the next attempt needs a new one.
  await stub.checkoutFailed(slot.key)
  return reply(502, { error: 'Test checkout unavailable' })
}

/** Stripe's own page, where a customer can change the card or cancel. */
async function portal(env: Env, accountId: string) {
  if (!billing(env)) return reply(503, { error: 'Test billing is disabled' })
  const customer = await account(env, accountId).customer()
  if (!customer) return reply(404, { error: 'No subscription' })
  try {
    const session = await stripeFor(env).billingPortal.sessions.create({ customer, return_url: env.CHECKOUT_ORIGIN + '/' })
    if (session.livemode === false && session.url.startsWith('https://billing.stripe.com/')) return reply(201, { url: session.url })
  } catch { /* Never return provider details to the client. */ }
  return reply(502, { error: 'Test billing unavailable' })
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
  /** Stripe's own status. An "incomplete" one is only ever the first. */
  status?: string
  /** It can still charge the customer, also while a payment is late. */
  open?: boolean
  customer?: string
}
interface Checkout {
  key: string
  /** In seconds. */
  expires: number
  url?: string
}
interface Grant {
  username: string
  expires: number
}
interface Ticket {
  nonce: string
  room: string
  role: string
  /** A family room, where a camera meets viewers who have accounts of their own. */
  shared: boolean
  expiresAt: number
}

/** SQLite-backed synchronous operations run without interleaving other requests. */
export class Account extends DurableObject<Env> {
  private get store() { return this.ctx.storage.kv }

  private usage() {
    const day = Math.floor(Date.now() / DAY)
    const saved = this.store.get<{ day: number; tickets: number; cameraTickets?: number; familyTickets?: number; relayGrants: number }>('usage')
    return { tickets: 0, cameraTickets: 0, familyTickets: 0, relayGrants: 0, ...(saved?.day === day && saved), day }
  }

  private migrateSubscription() {
    const old = this.store.get<Subscription>('subscription')
    if (!old) return
    this.store.put('sub:' + old.id, old)
    this.store.delete('subscription')
  }

  private subscriptions() {
    this.migrateSubscription()
    return [...this.store.list<Subscription>({ prefix: 'sub:' })].map(([, sub]) => sub)
  }

  private isOpen() {
    return this.subscriptions().some(sub => sub.open ?? (!sub.deleted && sub.until > 0))
  }

  /** The customer of the subscription that still runs, or else of the last one. */
  customer() {
    const known = this.subscriptions().filter(sub => sub.customer).sort((a, b) => a.created - b.created)
    return (known.filter(sub => sub.open).at(-1) ?? known.at(-1))?.customer
  }

  /** One checkout at a time: two open pages could start two subscriptions. Null while one runs. */
  checkoutSlot(): Checkout | null {
    if (this.isOpen()) return null
    const saved = this.store.get<Checkout>('checkout')
    if (saved && saved.expires * 1000 > Date.now()) return saved
    const slot = { key: 'perch-' + crypto.randomUUID(), expires: Math.floor(Date.now() / 1000) + CHECKOUT_SECONDS }
    this.store.put<Checkout>('checkout', slot)
    return slot
  }

  checkoutOpened(key: string, url: string) {
    const saved = this.store.get<Checkout>('checkout')
    if (saved?.key === key) this.store.put<Checkout>('checkout', { ...saved, url })
  }

  checkoutFailed(key: string) {
    const saved = this.store.get<Checkout>('checkout')
    // Another request with the same key can have opened the page meanwhile.
    if (saved?.key === key && !saved.url) this.store.delete('checkout')
  }

  status() {
    const subs = this.subscriptions()
    let until = 0
    if (this.env.STRIPE_TEST_WEBHOOK_SECRET?.startsWith('whsec_')) {
      const valid = prices(this.env)
      for (const sub of subs) {
        if (valid.includes(sub.price) && !sub.deleted) until = Math.max(until, sub.until)
      }
    }
    const active = until > Date.now()
    const { day, tickets, cameraTickets, familyTickets, relayGrants } = this.usage()
    return {
      plan: active ? 'plus_test' : 'free', expiresAt: active ? until : null,
      limits: active ? PLUS : FREE, usage: { tickets, cameraTickets, familyTickets, relayGrants }, resetsAt: (day + 1) * DAY,
      subscribed: this.isOpen(),
    }
  }

  private pending() {
    return (this.store.get<Ticket[]>('pending') ?? []).filter(t => t.expiresAt > Date.now())
  }

  issue(room: string, role: string, shared: boolean, tokenExpiry: number) {
    const usage = this.usage()
    const pending = this.pending()
    const counter = role !== 'camera' ? 'tickets' : shared ? 'familyTickets' : 'cameraTickets'
    if (usage[counter] >= this.status().limits[counter] || pending.filter(t => t.role === role && (role === 'viewer' || t.shared === shared)).length >= 16) return null
    const ticket = { nonce: crypto.randomUUID(), room, role, shared, expiresAt: Math.min(Date.now() + 30_000, tokenExpiry) }
    this.store.put('pending', [...pending, ticket])
    this.store.put('usage', { ...usage, [counter]: usage[counter] + 1 })
    return ticket
  }

  consume(nonce: string, room: string, role: string) {
    const pending = this.pending()
    const index = pending.findIndex(t => t.nonce === nonce && t.room === room && t.role === role)
    if (index < 0) return null
    const [ticket] = pending.splice(index, 1)
    this.store.put('pending', pending)
    return { shared: ticket!.shared }
  }

  reserveRelay(global: boolean) {
    const usage = this.usage()
    const limit = global ? GLOBAL_GRANTS : this.status().limits.relayGrants
    if (usage.relayGrants >= limit) return false
    this.store.put('usage', { ...usage, relayGrants: usage.relayGrants + 1 })
    return true
  }

  private grants() {
    return (this.store.get<Grant[]>('grants') ?? []).filter(grant => grant.expires > Date.now())
  }

  /** Keeps what is needed to end relay access early. False when the plan ended meanwhile. */
  async granted(usernames: string[], expires: number) {
    this.store.put('grants', [...this.grants(), ...usernames.map(username => ({ username, expires }))])
    if (this.status().limits.relayGrants > 0) return true
    await this.endRelay()
    return false
  }

  /** Ends the relay access of an account without the plan. False when some of it could not be ended. */
  async endRelay() {
    const { TURN_KEY_ID: key, TURN_KEY_API_TOKEN: token } = this.env
    const grants = this.grants()
    if (!grants.length || this.status().limits.relayGrants > 0) return true
    // Without the key nothing can be revoked any more. Access ends by itself within 7 hours.
    if (!key || !token) return true
    const ended = new Set<string>()
    await Promise.allSettled(grants.map(async ({ username }) => {
      const response = await fetch(
        `https://rtc.live.cloudflare.com/v1/turn/keys/${key}/credentials/${encodeURIComponent(username)}/revoke`,
        { method: 'POST', headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(5000) },
      )
      if (response.ok || response.status === 404) ended.add(username)
    }))
    const left = this.grants().filter(grant => !ended.has(grant.username))
    this.store.put('grants', left)
    return left.length === 0
  }

  update(next: Subscription) {
    this.migrateSubscription()
    const key = 'sub:' + next.id
    const prev = this.store.get<Subscription>(key)
    if (prev) {
      if (prev.event === next.event || prev.created > next.created) return
      if (prev.deleted) return
      // Stripe timestamps have second precision. "incomplete" always comes first. Otherwise a revocation wins a tie.
      if (prev.created === next.created && !next.deleted) {
        if (next.status === 'incomplete') return
        if (prev.status !== 'incomplete' && next.until >= prev.until) return
      }
    }
    this.store.put(key, next)
    // The checkout page is used up. After this subscription ends the customer can start again.
    if (next.open) this.store.delete('checkout')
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

async function accountStatus(env: Env, id: string) {
  const stub = account(env, id)
  const [status, customer] = [await stub.status(), await stub.customer()]
  return { ...status, checkout: !!billing(env) && !status.subscribed, manage: !!billing(env) && !!customer }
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
  if (path === ACCOUNT) return reply(200, { accountId: user.id, ...await accountStatus(env, user.id) })
  if (path === CHECKOUT) return checkout(env, user.id)
  if (path === PORTAL) return portal(env, user.id)

  const push = pushRoutes.includes(path)
  let body
  try { body = JSON.parse(await readBody(request, push ? 4608 : 1024)) } catch { /* invalid body */ }
  if (push) return pushRequest(env, user.id, path, body)
  if (typeof body?.room !== 'string' || !HASH.test(body.room) || !['camera', 'viewer'].includes(body.role) ||
      (body.shared !== undefined && typeof body.shared !== 'boolean'))
    return reply(400, { error: 'Invalid room or role' })
  const ticket = await stub.issue(body.room, body.role, body.shared === true, user.expiry)
  if (!ticket) return reply(429, { error: 'Ticket limit reached' })
  return reply(201, { ticket: user.id + '.' + ticket.nonce, expiresAt: ticket.expiresAt })
}

export async function redeem(env: Env, protocols: string, room: string, role: string) {
  const match = /(?:^|,)\s*ticket\.([a-f0-9]{64})\.([a-f0-9-]{36})\s*(?:,|$)/.exec(protocols)
  if (!configured(env) || !match) return
  const ticket = await account(env, match[1]!).consume(match[2]!, room, role)
  return ticket ? { accountId: match[1]!, shared: ticket.shared } : undefined
}

export const relayGranted = (env: Env, id: string, usernames: string[], expires: number) =>
  account(env, id).granted(usernames, expires)

export async function relayAllowed(env: Env, id: string) {
  return !!configured(env) && env.ACCESS_MODE === 'public' && env.RELAY === 'on' && env.PUBLIC_RELAY === 'on'
    && HASH.test(id) && await account(env, id).reserveRelay(false)
    && await account(env, 'global').reserveRelay(true)
}

async function webhook(request: Request, env: Env) {
  const secret = env.STRIPE_TEST_WEBHOOK_SECRET
  const valid = prices(env)
  if (!secret?.startsWith('whsec_') || !env.STRIPE_TEST_PRICE?.startsWith('price_')) return reply(503, { error: 'Billing disabled' })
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
  // Another product in the same Stripe account. A refusal would make Stripe send it again and again.
  if (sub?.object === 'subscription' && id === undefined) return reply(200, { ignored: true })
  if (sub?.object !== 'subscription' || sub.livemode !== false || typeof sub.id !== 'string' || !sub.id.startsWith('sub_') ||
      typeof id !== 'string' || !HASH.test(id)) return invalid()
  const deleted = event.type === 'customer.subscription.deleted'
  const item = Array.isArray(sub.items?.data)
    ? sub.items.data.find(i => valid.includes(i?.price?.id) && i.price.livemode === false) : undefined
  const until = item?.current_period_end
  const grant = !deleted && event.type !== 'customer.subscription.paused' && sub.status === 'active' &&
    !sub.pause_collection && until && Number.isSafeInteger(until * 1000) && until > event.created
  const stub = account(env, id)
  await stub.update({
    id: sub.id, created: event.created, event: event.id, price: item?.price.id ?? '', deleted, until: grant ? until * 1000 : 0,
    status: sub.status, open: !deleted && !['canceled', 'incomplete', 'incomplete_expired'].includes(sub.status),
    ...(typeof sub.customer === 'string' && { customer: sub.customer }),
  })
  // Stripe sends the event again after an error, and then this is tried again.
  if (!await stub.endRelay()) return reply(503, { error: 'Relay access not ended yet' })
  return reply(200, { received: true })
}

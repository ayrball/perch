/// <reference types="vite/client" />
import type { Auth0Client } from '@auth0/auth0-spa-js'

export const publicMode = () => import.meta.env.VITE_PERCH_ACCESS_MODE === 'public'
export const sameService = (service?: string) => location.protocol === 'https:' && service === location.origin
export const returnUrl = () => location.origin + location.pathname
const scope = 'perch:connect'
const audience = () => import.meta.env.VITE_AUTH0_AUDIENCE
const parameters = () => ({ audience: audience(), scope })
export const accountEvents = new EventTarget()

export function configured() {
  return location.protocol === 'https:' && /^[a-z0-9.-]+$/i.test(import.meta.env.VITE_AUTH0_DOMAIN ?? '') &&
    !!import.meta.env.VITE_AUTH0_CLIENT_ID && !!audience()
}

export interface Session {
  client: Auth0Client
  accountId?: string
  failed?: boolean
  plan?: string
  checkout?: boolean
  /** There is a customer page at Stripe, where a plan can be cancelled. */
  manage?: boolean
}

// React StrictMode can mount twice. Only redeem the redirect code once.
let startup: Promise<Session> | undefined
export function startAccount() {
  return startup ??= initialize()
}

async function initialize(): Promise<Session> {
  if (!publicMode() || !configured()) throw new Error('Hosted sign-in is unavailable.')
  const { Auth0Client } = await import('@auth0/auth0-spa-js')
  const client = new Auth0Client({
    domain: import.meta.env.VITE_AUTH0_DOMAIN,
    clientId: import.meta.env.VITE_AUTH0_CLIENT_ID,
    authorizationParams: { ...parameters(), redirect_uri: returnUrl() },
    cacheLocation: 'memory',
  })
  const query = new URLSearchParams(location.search)
  try {
    if (query.has('state') && (query.has('code') || query.has('error'))) {
      try {
        await client.handleRedirectCallback()
      } finally {
        history.replaceState(null, '', returnUrl())
      }
    } else await client.checkSession()
    if (!await client.isAuthenticated()) return { client }
    const response = await request(client, '/v1/account', AbortSignal.timeout(15000))
    if (!response.ok) return { client, failed: true }
    const { accountId, plan, checkout, manage } = await response.json()
    if (typeof accountId !== 'string' || !/^[a-f0-9]{64}$/.test(accountId)) return { client, failed: true }
    return { client, accountId, plan: plan === 'plus_test' ? 'Plus · test' : 'Free', checkout: checkout === true && plan === 'free', manage: manage === true }
  } catch {
    return { client, failed: true }
  }
}

async function request(client: Auth0Client, path: '/v1/account' | '/v1/tickets' | '/v1/checkout' | '/v1/portal', signal: AbortSignal, body?: string, refresh = false): Promise<Response> {
  if (location.protocol !== 'https:') throw new Error('HTTPS required.')
  const token = await client.getTokenSilently({ authorizationParams: parameters(), ...(refresh ? { cacheMode: 'off' as const } : {}) }).catch(() => {
    if (!signal.aborted) accountEvents.dispatchEvent(new Event('expired'))
    throw new Error('Sign in again.')
  })
  signal.throwIfAborted()
  const result = await fetch(location.origin + path, {
    method: body ? 'POST' : 'GET',
    headers: { Authorization: 'Bearer ' + token, ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body, signal, mode: 'same-origin', redirect: 'error', credentials: 'omit', cache: 'no-store',
  })
  if (result.status === 401 && !refresh && !signal.aborted) {
    return request(client, path, signal, body, true)
  }
  return result
}

async function openStripe(path: '/v1/checkout' | '/v1/portal', allowed: 'checkout' | 'manage', origin: string) {
  const session = await startAccount()
  if (!session.accountId || !session[allowed]) throw new Error('Unavailable')
  const res = await request(session.client, path, AbortSignal.timeout(15000), '{}')
  if (res.status !== 201) throw new Error('Unavailable')
  const { url } = await res.json()
  if (typeof url !== 'string' || new URL(url).origin !== origin) throw new Error('Invalid address')
  location.assign(url)
}

export const checkoutTestPlan = () => openStripe('/v1/checkout', 'checkout', 'https://checkout.stripe.com')
export const managePlan = () => openStripe('/v1/portal', 'manage', 'https://billing.stripe.com')

let retryAfter = 0

/** Minutes to wait after that many tickets without a connection. One page alone stays below the 60 of a day. */
const PAUSES = [0, 0, 0, 1, 2, 4, 8, 15, 30]
const attempts = new Map<string, { count: number; next: number }>()

/** Somebody looks at the page again: try once now. The count stays. */
export function allowAttempt(): void {
  attempts.forEach((value, room) => attempts.set(room, { ...value, next: 0 }))
}

/** The camera answered, or the network is a different one: try at once again. */
export function forgetAttempts(room?: string): void {
  if (room === undefined) attempts.clear()
  else attempts.delete(room)
}

/** Never send the account token to a service named by a pairing code. */
export async function viewerTicket(service: string, room: string, signal: AbortSignal, shared = false): Promise<string> {
  if (!publicMode() || !sameService(service) || !/^[a-f0-9]{64}$/.test(room)) throw new Error('Wrong service or room.')
  signal.throwIfAborted()
  if (Date.now() < retryAfter) throw new Error('Ticket limit reached.')
  const { count, next } = attempts.get(room) ?? { count: 0, next: 0 }
  if (Date.now() < next) throw new Error('Waiting before the next try.')
  const session = await startAccount()
  if (!session.accountId) throw new Error('Sign in first.')
  signal.throwIfAborted()
  const response = await request(session.client, '/v1/tickets', AbortSignal.any([signal, AbortSignal.timeout(15000)]),
    JSON.stringify({ room, role: 'viewer', ...(shared && { shared }) }))
  signal.throwIfAborted()
  if (response.status === 401) accountEvents.dispatchEvent(new Event('expired'))
  if (response.status === 429) {
    retryAfter = Date.now() + 60000
    accountEvents.dispatchEvent(new Event('limited'))
  }
  if (response.status !== 201) throw new Error('Ticket unavailable.')
  attempts.set(room, { count: count + 1, next: Date.now() + PAUSES[Math.min(count, PAUSES.length - 1)] * 60_000 })
  const { ticket, expiresAt } = await response.json()
  if (typeof ticket !== 'string' || !ticket.startsWith(session.accountId + '.') ||
      !/^[a-f0-9]{64}\.[a-f0-9-]{36}$/.test(ticket) || !Number.isFinite(expiresAt) || expiresAt <= 0) {
    throw new Error('Invalid ticket.')
  }
  return ticket
}

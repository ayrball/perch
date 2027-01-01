import { DurableObject } from 'cloudflare:workers'
import { importPKCS8, SignJWT } from 'jose'
import type { Env } from './index'

export interface PushConfig {
  PUSH: DurableObjectNamespace<PushRegistry>
  PUSH_TARGETS: DurableObjectNamespace<PushTarget>
  FCM_ENABLED?: string
  FCM_PROJECT_ID?: string
  FCM_CLIENT_EMAIL?: string
  FCM_PRIVATE_KEY?: string
}

const REGISTER = '/v1/push/register'
const REMOVE = '/v1/push/remove'
const WAKE = '/v1/push/wake'
export const pushRoutes = [REGISTER, REMOVE, WAKE]
const UUID = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i
const DAY = 86_400_000
const MAX_DEVICES = 8
const TOKEN_URL = 'https://oauth2.googleapis.com/token'
const SCOPE = 'https://www.googleapis.com/auth/firebase.messaging'

function enabled(env: Env) {
  return env.ACCESS_MODE === 'public' && env.FCM_ENABLED === 'on' &&
    /^[a-z][a-z0-9-]{4,28}[a-z0-9]$/.test(env.FCM_PROJECT_ID ?? '') &&
    env.FCM_CLIENT_EMAIL?.endsWith('.iam.gserviceaccount.com') && !!env.FCM_PRIVATE_KEY
}

export async function pushRequest(env: Env, id: string, path: string, body: unknown) {
  const reply = (status: number, error?: string) =>
    Response.json(error ? { error } : { ok: true }, { status, headers: { 'Cache-Control': 'no-store' } })
  // Removal remains available after the operator turns off delivery.
  if (path !== REMOVE && !enabled(env)) return reply(503, 'Push unavailable')
  const invalid = () => reply(400, 'Invalid push request')
  if (!body || typeof body !== 'object' || Array.isArray(body)) return invalid()
  const fields = Object.keys(body).length
  const { device, token, eventId } = body as Record<string, unknown>
  const registry = env.PUSH.get(env.PUSH.idFromName(id))
  try {
    if (path === WAKE) {
      if (fields !== 0 && (fields !== 1 || typeof eventId !== 'string' || !UUID.test(eventId))) return invalid()
      const result = await registry.wake(typeof eventId === 'string' ? eventId.toLowerCase() : undefined)
      if (result === 'limited') return reply(429, 'Push limit reached')
      if (result !== 'ok') return reply(503, 'Push unavailable')
    } else {
      if (typeof device !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(device)) return invalid()
      if (path === REMOVE) {
        if (fields !== 1) return invalid()
        await registry.remove(device)
      } else {
        if (fields !== 2 || typeof token !== 'string' || !/^[A-Za-z0-9:_-]{1,4096}$/.test(token))
          return invalid()
        if (!await registry.register(device, token)) return reply(429, 'Push limit reached')
      }
    }
    return reply(200)
  } catch {
    // Provider errors can contain the registration token. Never log or forward them.
    return reply(503, 'Push unavailable')
  }
}

type Receipt = { expires: number; pending: string[] }
type WakeResult = 'limited' | 'failed' | 'ok'
type Registration = { device: string; digest: string; lease: string; expires: number }
type Quota = { day: number; registrations: number; wakes: number; minute: number; burst: number }
type Destination = { token: string; lease: string; expires: number }

/** One registry per verified account. Store only references to the token owners. */
export class PushRegistry extends DurableObject<Env> {
  private get store() { return this.ctx.storage.kv }

  private inFlight = new Map<string, Promise<WakeResult>>()

  private async schedule(expiry: number) {
    const next = await this.ctx.storage.getAlarm()
    if (next === null || next > expiry) await this.ctx.storage.setAlarm(expiry)
  }

  private devices() {
    return (this.store.get<Registration[]>('devices') ?? []).filter(d => d.expires > Date.now())
  }

  private target(digest: string) {
    const targets = this.env.PUSH_TARGETS
    return targets.get(targets.idFromName(digest))
  }

  private reserve(action: 'register' | 'wake') {
    const day = Math.floor(Date.now() / DAY)
    const minute = Math.floor(Date.now() / 60_000)
    let usage = this.store.get<Quota>('usage')
    if (usage?.day !== day) usage = { day, registrations: 0, wakes: 0, minute, burst: 0 }
    if (usage.minute !== minute) Object.assign(usage, { minute, burst: 0 })
    if (action === 'register') {
      if (usage.registrations >= 60) return false
      usage.registrations++
    } else {
      if (usage.wakes >= 120 || usage.burst >= 5) return false
      usage.wakes++
      usage.burst++
    }
    this.store.put('usage', usage)
    return true
  }

  async register(device: string, token: string) {
    if (!this.reserve('register')) return false
    const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(token))
    const digest = Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, '0')).join('')
    // Serialize changes only for this account. No provider calls inside this section.
    return this.ctx.blockConcurrencyWhile(async () => {
      const devices = this.devices()
      const keep = devices.filter(d => d.device !== device && d.digest !== digest)
      if (keep.length >= MAX_DEVICES) return false
      const old = devices.find(d => d.device === device && d.digest !== digest)
      if (old) await this.target(old.digest).release(old.lease)
      const renewal = devices.find(d => d.device === device && d.digest === digest)
      const expires = Date.now() + 30 * DAY
      const lease = await this.target(digest).claim(token, expires, renewal?.lease)
      this.store.put('devices', [...keep, { device, digest, lease, expires }])
      await this.schedule(expires)
      return true
    })
  }

  async remove(device: string) {
    await this.ctx.blockConcurrencyWhile(async () => {
      const devices = this.devices()
      const old = devices.find(d => d.device === device)
      if (!old) return
      await this.target(old.digest).release(old.lease)
      this.store.put('devices', devices.filter(d => d.device !== device))
    })
  }

  override async alarm() {
    const active = this.devices()
    if (active.length) this.store.put('devices', active)
    else this.store.delete('devices')
    let next = Math.min(...active.map(d => d.expires))
    for (const [key, receipt] of this.store.list<Receipt>({ prefix: 'wake:' })) {
      if (receipt.expires <= Date.now()) this.store.delete(key)
      else next = Math.min(next, receipt.expires)
    }
    if (Number.isFinite(next)) await this.ctx.storage.setAlarm(next)
  }

  async wake(eventId?: string) {
    if (!enabled(this.env)) return 'failed'
    if (!eventId) return this.deliver()
    const key = 'wake:' + eventId
    const running = this.inFlight.get(key)
    if (running) return running
    const attempt = this.deliver(key)
    this.inFlight.set(key, attempt)
    try {
      return await attempt
    } finally {
      this.inFlight.delete(key)
    }
  }

  private async deliver(key?: string): Promise<WakeResult> {
    let devices = this.devices()
    const previous = key ? this.store.get<Receipt>(key) : undefined
    const receipt = previous && previous.expires > Date.now() ? previous : undefined
    if (receipt) {
      // Only retry the original recipients. Never redirect an old event to a new login.
      devices = devices.filter(d => receipt.pending.includes(d.lease))
      if (!devices.length) return 'ok'
    }
    if (!this.reserve('wake')) return 'limited'
    const expires = receipt?.expires ?? Date.now() + DAY
    const pending = new Set(devices.map(d => d.lease))
    const save = () => {
      if (key) this.store.put<Receipt>(key, { expires, pending: [...pending] })
    }
    if (key) {
      save()
      await this.schedule(expires)
    }
    await Promise.allSettled(devices.map(async d => {
      const result = await this.target(d.digest).wake(d.lease)
      if (result === 'failed') return
      if (result === 'stale') this.store.put('devices', this.devices().filter(item => item.lease !== d.lease))
      pending.delete(d.lease)
      save()
    }))
    return pending.size ? 'failed' : 'ok'
  }
}

/** One object per token digest. Only the latest random lease may send or remove it. */
export class PushTarget extends DurableObject<Env> {
  private access?: { bearer: string; until: number }
  private get store() { return this.ctx.storage.kv }

  async claim(token: string, expires: number, previous?: string) {
    const lease = previous && this.current(previous) ? previous : crypto.randomUUID()
    this.store.put<Destination>('target', { token, expires, lease })
    await this.ctx.storage.setAlarm(expires)
    return lease
  }

  release(lease: string) {
    if (this.store.get<Destination>('target')?.lease === lease) this.store.delete('target')
  }

  override async alarm() {
    const target = this.store.get<Destination>('target')
    if (!target) return
    if (target.expires <= Date.now()) this.store.delete('target')
    else await this.ctx.storage.setAlarm(target.expires)
  }

  private current(lease: string) {
    const target = this.store.get<Destination>('target')
    return target?.lease === lease && target.expires > Date.now() ? target : undefined
  }

  async wake(lease: string) {
    if (!enabled(this.env)) return 'failed'
    if (!this.current(lease)) return 'stale'
    try {
      const bearer = await this.authorize()
      // Login may have changed during OAuth. Start the fetch without another await.
      const target = this.current(lease)
      if (!target) return 'stale'
      return await this.send(target, bearer)
    } catch {
      return 'failed'
    }
  }

  private async authorize() {
    if (this.access && Date.now() < this.access.until) return this.access.bearer
    const key = await importPKCS8(this.env.FCM_PRIVATE_KEY!.replace(/\\n/g, '\n'), 'RS256')
    const assertion = await new SignJWT({ scope: SCOPE }).setProtectedHeader({ alg: 'RS256' })
      .setIssuer(this.env.FCM_CLIENT_EMAIL!).setAudience(TOKEN_URL).setIssuedAt().setExpirationTime('1h').sign(key)
    const response = await fetch(TOKEN_URL, {
      method: 'POST', redirect: 'manual', signal: AbortSignal.timeout(5000),
      body: new URLSearchParams({ grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer', assertion }),
    })
    if (!response.ok) throw new Error('Authorization failed')
    const { access_token, expires_in } = await response.json<{ access_token: string; expires_in: number }>()
    if (typeof access_token !== 'string' || !access_token || !Number.isFinite(expires_in) || expires_in <= 0)
      throw new Error('Invalid authorization')
    this.access = { bearer: access_token, until: Date.now() + (Math.min(expires_in, 3600) - 60) * 1000 }
    return access_token
  }

  private async send({ token, lease }: Destination, bearer: string) {
    const url = `https://fcm.googleapis.com/v1/projects/${this.env.FCM_PROJECT_ID}/messages:send`
    const response = await fetch(url, {
      method: 'POST', redirect: 'manual', signal: AbortSignal.timeout(5000),
      headers: { Authorization: 'Bearer ' + bearer, 'Content-Type': 'application/json' },
      body: JSON.stringify({ message: { token, data: { perch: 'wake' }, android: { ttl: '90s' } } }),
    })
    if (response.ok) return 'ok'
    if (response.status === 401 && this.access?.bearer === bearer) this.access = undefined
    if (response.status !== 404) return 'failed'
    const { error } = await response.json<{ error?: { details?: { '@type': string; errorCode: string }[] } }>()
    if (!error?.details?.some(d => d['@type'] === 'type.googleapis.com/google.firebase.fcm.v1.FcmError' &&
      d.errorCode === 'UNREGISTERED')) return 'failed'
    this.release(lease)
    return 'stale'
  }
}

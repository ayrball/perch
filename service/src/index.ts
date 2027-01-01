export { PushRegistry, PushTarget } from './push'
import { accountRequest, accountRoutes, redeem, relayAllowed, relayGranted, WEBHOOK, type AccountConfig } from './accounts'
export { Account } from './accounts'
import { DurableObject } from 'cloudflare:workers'

/**
 * Introduces a viewer to a camera when they are on different networks. It passes on one sealed
 * offer and one sealed answer; after that the two phones talk directly, or through a relay.
 *
 * The two phones derive everything from the camera's access code, which never comes here:
 * a key that lets them into their room, and other keys that seal the messages.
 */
export interface Env extends AccountConfig {
  ROOMS: DurableObjectNamespace<Room>
  CONNECTS: RateLimit
  RELAY?: string
  TURN_KEY_ID?: string
  TURN_KEY_API_TOKEN?: string
  /** Only for local tests: a JSON list that replaces the servers of Cloudflare. */
  TEST_ICE_SERVERS?: string
}

interface IceServer {
  urls: string[]
  username?: string
  credential?: string
}

interface Seat {
  accountId?: string
  role: 'camera' | 'viewer'
  id: string
  joined: number
  /** Start of the current minute, and the messages in it. */
  since: number
  count: number
}

const PROTOCOL = 'perch1'
const PATH = /^\/v1\/rooms\/([0-9a-f]{64})\/(camera|viewer)$/
const MAX_VIEWERS = 8
const MAX_MESSAGE_CHARS = 64 * 1024
const MAX_MESSAGES_A_MINUTE = 120
/** Longer than a viewer keeps one tunnel (6 h) plus the time an entry is reused (1 h). */
const ICE_SECONDS = 12 * 3600
/** Public credentials cover one 6-hour tunnel with an hour of margin. Never cache them. */
const PUBLIC_ICE_SECONDS = 7 * 3600
const ICE_REUSE_MS = 3600_000
const STUN: IceServer = { urls: ['stun:stun.cloudflare.com:3478'] }

const json = (status: number, error: string) => Response.json({ error }, { status })

export default {
  async fetch(request, env): Promise<Response> {
    const { pathname } = new URL(request.url)
    if (pathname === '/v1/health') return Response.json({ ok: true })
    const isPublic = env.ACCESS_MODE === 'public'
    if (env.ACCESS_MODE !== undefined && env.ACCESS_MODE !== 'private' && !isPublic)
      return json(503, 'Invalid access mode')
    if (isPublic && accountRoutes.includes(pathname)) {
      const ip = request.headers.get('CF-Connecting-IP') ?? 'unknown'
      const key = (pathname === WEBHOOK ? 'billing:' : 'accounts:') + ip
      if (!(await env.CONNECTS.limit({ key })).success) return json(429, 'Too many requests')
      return accountRequest(request, env, pathname)
    }
    const match = PATH.exec(pathname)
    if (!match) return json(404, 'Not found')
    if (request.headers.get('Upgrade')?.toLowerCase() !== 'websocket') return json(426, 'Use a WebSocket')

    const { success } = await env.CONNECTS.limit({ key: request.headers.get('CF-Connecting-IP') ?? 'unknown' })
    if (!success) return json(429, 'Too many connections, try again in a minute')

    // A room's address is the hash of its key, so knowing the address (from a log) opens nothing.
    const key = /(?:^|,)\s*key\.([0-9a-f]{64})\s*(?:,|$)/.exec(request.headers.get('Sec-WebSocket-Protocol') ?? '')?.[1]
    if (!key || (await sha256(key)) !== match[1]) return json(403, 'Wrong key')

    const ticket = isPublic
      ? await redeem(env, request.headers.get('Sec-WebSocket-Protocol') ?? '', match[1]!, match[2]!)
      : undefined
    if (isPublic && !ticket) return json(401, 'Valid ticket required')
    const accountId = ticket?.accountId
    // A family member has an account of their own. The camera opens that room on purpose, and only the key lets anybody in.
    const name = ticket ? (ticket.shared ? 'family' : accountId) + ':' + match[1] : match[1]!
    const headers = new Headers({ Upgrade: 'websocket' })
    if (accountId) headers.set('X-Account', accountId)
    if (ticket?.shared) headers.set('X-Shared', '1')
    return env.ROOMS.get(env.ROOMS.idFromName(name)).fetch(
      new Request(`https://room/${match[2]}`, { headers }),
    )
  },
} satisfies ExportedHandler<Env>

async function sha256(hex: string): Promise<string> {
  const bytes = Uint8Array.from(hex.match(/../g)!, pair => parseInt(pair, 16))
  const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
  return Array.from(hash, byte => byte.toString(16).padStart(2, '0')).join('')
}

/** One camera and those who want to watch it. It sleeps, without cost, while nobody says anything. */
export class Room extends DurableObject<Env> {
  override async fetch(request: Request): Promise<Response> {
    const role = new URL(request.url).pathname === '/camera' ? 'camera' : 'viewer'
    if (role === 'camera' && request.headers.has('X-Shared')) {
      // Family members know the key too. Only the account that opened the room can be its camera.
      const account = request.headers.get('X-Account')
      const owner = await this.ctx.storage.get<string>('owner')
      if (owner && owner !== account) return json(403, 'Another account owns this camera')
      if (!owner) await this.ctx.storage.put('owner', account)
    }
    if (role === 'camera') {
      // A phone that changed networks leaves its old connection behind.
      for (const old of this.ctx.getWebSockets('camera')) old.close(4000, 'replaced')
    } else {
      const viewers = this.viewers()
      for (const old of viewers.slice(0, Math.max(0, viewers.length - MAX_VIEWERS + 1))) old.close(4001, 'too many')
    }

    const accountId = request.headers.get('X-Account') ?? undefined
    const pair = new WebSocketPair()
    const seat: Seat = { accountId, role, id: crypto.randomUUID(), joined: Date.now(), since: Date.now(), count: 0 }
    this.ctx.acceptWebSocket(pair[1], [role])
    pair[1].serializeAttachment(seat)

    if (role === 'camera') {
      const waiting = this.viewers()
      if (waiting.length > 0) {
        const ready = await this.ready(accountId)
        for (const viewer of waiting) send(viewer, ready)
      }
    } else if (this.camera()) {
      send(pair[1], await this.ready(this.owner()))
    } else {
      send(pair[1], { t: 'away' })
    }
    return new Response(null, { status: 101, webSocket: pair[0], headers: { 'Sec-WebSocket-Protocol': PROTOCOL } })
  }

  override async webSocketMessage(socket: WebSocket, message: string | ArrayBuffer): Promise<void> {
    const seat = socket.deserializeAttachment() as Seat
    const now = Date.now()
    if (now - seat.since >= 60_000) Object.assign(seat, { since: now, count: 0 })
    seat.count++
    socket.serializeAttachment(seat)
    if (seat.count > MAX_MESSAGES_A_MINUTE) return socket.close(4008, 'too many messages')
    if (typeof message !== 'string' || message.length > MAX_MESSAGE_CHARS) return socket.close(1009, 'too big')

    const body = parse(message)
    if (typeof body?.data !== 'string') return
    if (seat.role === 'viewer' && body.t === 'offer') {
      const camera = this.camera()
      if (camera) send(camera, { t: 'offer', from: seat.id, data: body.data, ice: await this.ice(this.owner()) })
      else send(socket, { t: 'away' })
    } else if (seat.role === 'camera' && body.t === 'answer') {
      const viewer = this.viewers().find(item => (item.deserializeAttachment() as Seat).id === body.to)
      if (viewer) send(viewer, { t: 'answer', data: body.data })
    }
  }

  override webSocketClose(socket: WebSocket, code: number): void {
    try {
      socket.close(code === 1005 || code === 1006 ? 1000 : code)
    } catch {
      // Already closed by the runtime.
    }
  }

  private camera(): WebSocket | undefined {
    return this.ctx.getWebSockets('camera').filter(open).at(-1)
  }

  /** The camera's account pays for the relay, also when a family member watches. */
  private owner(): string | undefined {
    return (this.camera()?.deserializeAttachment() as Seat | undefined)?.accountId
  }

  /** Oldest first. */
  private viewers(): WebSocket[] {
    const joined = (socket: WebSocket) => (socket.deserializeAttachment() as Seat).joined
    return this.ctx.getWebSockets('viewer').filter(open).sort((a, b) => joined(a) - joined(b))
  }

  private async ready(accountId?: string) {
    return { t: 'ready', ice: await this.ice(accountId) }
  }

  /** Only asked for while both a camera and a viewer are here. */
  private async ice(accountId?: string): Promise<IceServer[]> {
    const { env } = this
    const isPublic = env.ACCESS_MODE === 'public'
    // A socket left over from a mode change must never receive the other mode's credentials.
    if (isPublic !== Boolean(accountId) || (env.ACCESS_MODE && !['public', 'private'].includes(env.ACCESS_MODE)))
      return [STUN]
    if (!isPublic && env.TEST_ICE_SERVERS) return JSON.parse(env.TEST_ICE_SERVERS) as IceServer[]
    if (env.RELAY === 'off' || !env.TURN_KEY_ID || !env.TURN_KEY_API_TOKEN) return [STUN]
    try {
      if (accountId) {
        if (!await relayAllowed(env, accountId)) return [STUN]
      } else {
        const saved = await this.ctx.storage.get<{ at: number; servers: IceServer[] }>('ice')
        if (saved && Date.now() - saved.at < ICE_REUSE_MS) return saved.servers
      }
      const response = await fetch(
        `https://rtc.live.cloudflare.com/v1/turn/keys/${env.TURN_KEY_ID}/credentials/generate-ice-servers`,
        {
          method: 'POST',
          headers: { Authorization: `Bearer ${env.TURN_KEY_API_TOKEN}`, 'Content-Type': 'application/json' },
          body: JSON.stringify(accountId ? { ttl: PUBLIC_ICE_SECONDS, customIdentifier: accountId } : { ttl: ICE_SECONDS }),
          signal: AbortSignal.timeout(3000),
        },
      )
      if (!response.ok) throw new Error(`status ${response.status}`)
      const servers = pick(((await response.json()) as { iceServers: IceServer[] }).iceServers)
      if (servers.length === 0) throw new Error('no usable address')
      if (accountId) {
        const usernames = [...new Set(servers.flatMap(server => server.username ?? []))]
        if (!await relayGranted(env, accountId, usernames, Date.now() + PUBLIC_ICE_SECONDS * 1000)) return [STUN]
      } else await this.ctx.storage.put('ice', { at: Date.now(), servers })
      return servers
    } catch {
      console.error('No relay access')
      return [STUN] // most networks connect without the relay
    }
  }
}

/** Each address makes connecting slower, so only the fastest one and the one that passes firewalls. */
function pick(servers: IceServer[]): IceServer[] {
  const wanted = [/^stun:.*:3478$/, /^turn:.*:3478\?transport=udp$/, /^turns:.*:443\?transport=tcp$/]
  return servers
    .map(server => ({ ...server, urls: server.urls.filter(url => wanted.some(rule => rule.test(url))) }))
    .filter(server => server.urls.length > 0)
}

const open = (socket: WebSocket) => socket.readyState === WebSocket.OPEN

function send(socket: WebSocket, message: object): void {
  try {
    socket.send(JSON.stringify(message))
  } catch {
    // It closed a moment ago.
  }
}

function parse(text: string): Record<string, unknown> | null {
  try {
    const value: unknown = JSON.parse(text)
    return typeof value === 'object' && value !== null ? (value as Record<string, unknown>) : null
  } catch {
    return null
  }
}

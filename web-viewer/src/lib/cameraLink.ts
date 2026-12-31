import { publicMode } from './account'
import { awayKeys, canSeal, newChallenge } from './awayKeys'
import { PerchApiError, PerchClient, RateLimitedError, UnauthorizedError, type Status } from './api'
import { mergeHosts, pairingKey, type Camera } from './cameras'
import { cameraBack, canTunnel, openTunnel, type Tunnel } from './tunnel'
import { backoffDelay, closeAfterWhep } from './whep'

export type Connection = 'connecting' | 'online' | 'offline' | 'unauthorized' | 'rate_limited' | 'paused'

export const NETWORK_PAUSED = 'Network changed. Reconnect to your trusted camera network. Then reload this page.'

export interface LinkState {
  connection: Connection
  /** The latest status. Null unless the camera is online, so old news is never shown as current. */
  status: Status | null
  /** Talks to the address that answered. Null while the camera can't be reached. */
  client: PerchClient | null
  /** Live video address of the same host. */
  whepUrl: string | null
  /** The way there when the camera is on another network. */
  tunnel: Tunnel | null
}

export const STATUS_POLL_MS = 2000
/** While the page is in the background. */
export const HIDDEN_POLL_MS = 30_000
export const SEARCH_TIMEOUT_MS = 3000
/** At home the phone answers sooner than this, and then nobody needs the service. */
export const HOME_FIRST_MS = 1200
/** The phone blocks an address for a minute after 5 wrong codes, so a refused code is tried rarely. */
export const REFUSED_PAUSE_MS = 60_000
/** One lost request on Wi-Fi is normal and must not blank the picture. */
const FAILURES_BEFORE_SEARCH = 2

const NOT_CONNECTED = { status: null, client: null, whepUrl: null, tunnel: null }
const CONNECTING: LinkState = { connection: 'connecting', ...NOT_CONNECTED }

class WrongCameraError extends PerchApiError {
  constructor() {
    super('A different camera answered.')
  }
}

const pollDelay = () => (document.hidden ? HIDDEN_POLL_MS : STATUS_POLL_MS)

/** An https page may not talk to an address at home, so it always takes the way through the service. */
export const homeAllowed = () => location.protocol !== 'https:'

interface Way {
  /** Null for the way through the service. */
  host: string | null
  tunnel: Tunnel | null
  client: PerchClient
  base: string
}

type Found = { way: Way; status: Status }

const baseUrl = (host: string, port: number) => `http://${host}:${port}`

/** Shared by all local clients, including ones still held by an old control or media session. */
export class LocalNetwork {
  private controller = new AbortController()
  changed = false
  offline = false

  get signal() {
    return this.controller.signal
  }

  change(online: boolean): void {
    this.changed = true
    this.offline = !online
    this.controller.abort()
    this.controller = new AbortController()
  }
}

/**
 * The connection to one paired camera: finds the address that works, polls its status and starts
 * over when it stops answering. It only ever talks to addresses in the camera's own list, and to
 * the camera itself through its service.
 */
export class CameraLink {
  state: LinkState = CONNECTING

  private camera: Camera
  private readonly onState: (state: LinkState) => void
  private readonly onCamera: (camera: Camera, previous: Camera) => void
  private way: Way | null = null
  /** The tunnel is connected, but its first status has not yet won the search. */
  private pendingTunnel: AbortSignal | null = null
  private failures = 0
  private searches = 0
  private timer: ReturnType<typeof setTimeout> | undefined
  /** Aborts whatever request is running; a new one is made for every step. */
  private step = new AbortController()
  private pairing = new AbortController()
  private stopped = false
  /** Bumped whenever a command result is adopted, so an older poll cannot overwrite it. */
  private adopted = 0

  constructor(
    camera: Camera,
    onState: (state: LinkState) => void,
    onCamera: (camera: Camera, previous: Camera) => void,
    private readonly network = new LocalNetwork(),
  ) {
    this.camera = camera
    this.onState = onState
    this.onCamera = onCamera
  }

  get pairingSignal(): AbortSignal {
    return this.pairing.signal
  }

  private readonly onCameraBack = (token: string) => {
    if (token === this.camera.token && !document.hidden) this.wake()
  }

  start(): void {
    cameraBack.add(this.onCameraBack)
    void this.search()
  }

  stop(): void {
    this.stopped = true
    this.pairing.abort()
    cameraBack.delete(this.onCameraBack)
    this.leave()
    this.step.abort()
    clearTimeout(this.timer)
  }

  /** The page is on screen again: what it shows can be old, so ask now. */
  wake(): void {
    if (this.state.client) void this.poll()
    else if (this.state.connection === 'offline') void this.search()
  }

  /** Retire local routes even in the background. An established tunnel keeps its own identity. */
  networkChanged(): void {
    if (this.pendingTunnel && !this.pendingTunnel.aborted) {
      // The network signal already cancelled local requests. Don't let wake() restart this search.
      this.setState(CONNECTING)
      return
    }
    if (this.way?.tunnel || !homeAllowed() || !this.camera.hosts.length) return
    this.step.abort()
    clearTimeout(this.timer)
    this.leave()
    this.setState({ connection: canSeal() ? 'offline' : 'paused', ...NOT_CONNECTED })
  }

  /** Adopts a changed name or list of addresses. */
  update(camera: Camera, intermediateHosts?: readonly string[]): void {
    const { way, camera: before } = this
    this.camera = camera
    const sameHosts = camera.hosts.join() === before.hosts.join()
    const allowed = way && (way.host === null || camera.hosts.includes(way.host))
    // A queued storage event may have withdrawn this route even if it is listed again now.
    const withdrawn = intermediateHosts && (way
      ? way.host !== null && !intermediateHosts.includes(way.host)
      : before.hosts.some(host => !intermediateHosts.includes(host)))
    if (pairingKey(camera) !== pairingKey(before)) {
      this.pairing.abort()
      this.pairing = new AbortController()
    } else if (!withdrawn && (sameHosts || allowed)) return
    // The pairing changed or the address in use left the list.
    this.leave()
    this.setState(CONNECTING)
    void this.search()
  }

  /** Adopts the status a command returned, so the page does not wait for the next poll. */
  applyStatus(client: PerchClient, status: Status): void {
    if (this.stopped || client.inactive || this.way?.client !== client || status.cameraId !== this.camera.id) return
    this.adopted++
    this.setState({ ...this.state, status })
  }

  private setState(state: LinkState): void {
    if (this.stopped) return
    this.state = state
    this.onState(state)
  }

  /** Ends the way in use. */
  private leave(): void {
    const { way } = this
    this.way = null
    if (way?.tunnel) {
      way.tunnel.onLost = null
      closeAfterWhep(way.tunnel)
    }
    way?.client.retire()
  }

  private later(delayMs: number, step: () => Promise<void>): void {
    clearTimeout(this.timer)
    this.timer = setTimeout(() => void step.call(this), delayMs)
  }

  private newStep(): AbortSignal {
    this.step.abort()
    clearTimeout(this.timer)
    this.step = new AbortController()
    return this.step.signal
  }

  private async statusFrom(client: PerchClient, signal: AbortSignal, timeoutMs?: number): Promise<Status> {
    const status = await client.getStatus({ signal, timeoutMs })
    // After a router hands out addresses again, another camera can sit on this one's address.
    if (status.cameraId !== this.camera.id) throw new WrongCameraError()
    return status
  }

  /** Without sending the code: an address at home can belong to another device on another network. */
  private async prove(client: PerchClient, signal: AbortSignal): Promise<void> {
    const challenge = newChallenge()
    const answer = await client.getProof(challenge, { signal, timeoutMs: SEARCH_TIMEOUT_MS })
    // Another camera of the same owner can have this address now.
    if (answer?.cameraId !== this.camera.id) throw new WrongCameraError()
    if (answer.proof !== (await (await awayKeys(this.camera.token)).proof(challenge))) throw new UnauthorizedError()
  }

  private async tryHome(host: string, signal: AbortSignal): Promise<Found> {
    const { port, token } = this.camera
    const base = baseUrl(host, port)
    const client = new PerchClient({ controlUrl: base, token, networkSignal: this.network.signal })
    if (this.network.changed || (this.camera.service && canSeal())) await this.prove(client, signal)
    if (signal.aborted) throw new DOMException('Aborted', 'AbortError')
    return { way: { host, tunnel: null, client, base }, status: await this.statusFrom(client, signal, SEARCH_TIMEOUT_MS) }
  }

  private async tryAway(service: string, delayMs: number, signal: AbortSignal): Promise<Found> {
    if (delayMs > 0) await new Promise(resolve => setTimeout(resolve, delayMs))
    if (signal.aborted) throw new DOMException('Aborted', 'AbortError')
    const { token } = this.camera
    const tunnel = await openTunnel(service, token, signal, this.pairing.signal)
    try {
      if (signal.aborted) throw new DOMException('Aborted', 'AbortError')
      this.pendingTunnel = signal
      const client = new PerchClient({ controlUrl: tunnel.origin, token, fetch: tunnel.fetch })
      const status = await this.statusFrom(client, signal)
      return { way: { host: null, tunnel, client, base: tunnel.origin }, status }
    } catch (error) {
      if (this.pendingTunnel === signal) this.pendingTunnel = null
      tunnel.close()
      throw error
    }
  }

  /** Asks every address at once, a little later also the service, and keeps the first that answers. */
  private async search(): Promise<void> {
    if (this.stopped) return
    const signal = this.newStep()
    this.leave()
    const { service } = this.camera
    const hosts = homeAllowed() ? this.camera.hosts : []
    // Also applies to links added or replaced after the event, and to every retry.
    if (hosts.length && this.network.changed && !canSeal()) {
      return this.setState({ connection: 'paused', ...NOT_CONNECTED })
    }
    if (hosts.length && this.network.offline) {
      return this.setState({ connection: 'offline', ...NOT_CONNECTED })
    }
    const attempts = new AbortController()
    const cancel = () => attempts.abort()
    signal.addEventListener('abort', cancel)
    const local = this.network.signal
    let retireLocal: (() => void) | undefined
    let done = false

    try {
      const tries = hosts.map(host => this.tryHome(host, attempts.signal))
      let winner: Found
      if (service && canTunnel()) {
        const away = this.tryAway(service, hosts.length > 0 ? HOME_FIRST_MS : 0, attempts.signal)
        // It can still arrive after an address at home won.
        void away.then(late => done && late.way !== this.way && late.way.tunnel?.close(), () => undefined)
        if (hosts.length) {
          // On a switch, wait only for the tunnel, even if a local fetch ignores cancellation.
          const changed = new Promise<null>(resolve => {
            retireLocal = () => resolve(null)
            local.addEventListener('abort', retireLocal)
          })
          const first = await Promise.race([Promise.any([...tries, away]), changed])
          winner = first && !first.way.client.networkSignal?.aborted ? first : await away
        } else winner = await away
      } else {
        winner = await Promise.any(tries)
      }
      const { way, status } = winner
      if (signal.aborted) return way.tunnel?.close()
      this.way = way
      this.searches = 0
      this.failures = 0
      if (way.tunnel) {
        way.tunnel.onLost = () => {
          if (this.way === way) this.startOver()
        }
      }
      this.setState({ connection: 'online', status, client: way.client, whepUrl: `${way.base}/api/whep`, tunnel: way.tunnel })
      this.learn(status)
      if (!signal.aborted) this.later(pollDelay(), this.poll)
    } catch (error) {
      if (signal.aborted) return
      this.lost(error instanceof AggregateError ? error.errors : [error])
    } finally {
      done = true
      if (this.pendingTunnel === attempts.signal) this.pendingTunnel = null
      if (retireLocal) local.removeEventListener('abort', retireLocal)
      signal.removeEventListener('abort', cancel)
      cancel()
    }
  }

  private startOver(): void {
    this.leave()
    this.setState({ connection: 'offline', ...NOT_CONNECTED })
    void this.search()
  }

  private async poll(): Promise<void> {
    const { client } = this.state
    if (this.stopped || !client) return
    const signal = this.newStep()
    const adopted = this.adopted
    try {
      const status = await this.statusFrom(client, signal)
      if (signal.aborted) return
      this.failures = 0
      if (adopted === this.adopted) this.setState({ ...this.state, status })
      this.learn(status)
    } catch (error) {
      if (signal.aborted) return
      if (error instanceof UnauthorizedError || error instanceof RateLimitedError) return this.lost([error])
      this.failures++
      if (error instanceof WrongCameraError || this.failures >= FAILURES_BEFORE_SEARCH) {
        return this.startOver()
      }
    }
    if (!signal.aborted) this.later(pollDelay(), this.poll)
  }

  /** No address worked. A refused code only counts when no address accepted it. */
  private lost(errors: unknown[]): void {
    this.leave()
    const limited = errors.some(error => error instanceof RateLimitedError)
    const refused = errors.some(error => error instanceof UnauthorizedError)
    const connection = limited ? 'rate_limited' : refused ? 'unauthorized' : 'offline'
    this.setState({ connection, ...NOT_CONNECTED })
    const pause = backoffDelay(this.searches++)
    if (connection !== 'offline') this.later(REFUSED_PAUSE_MS, this.search)
    else this.later(document.hidden ? Math.max(pause, HIDDEN_POLL_MS) : pause, this.search)
  }

  /** Keeps the saved name and addresses up to date with what the camera reports. */
  private learn(status: Status): void {
    const { camera, way } = this
    if (!way) return
    // A hosted viewer always uses the paired origin, even if guest status omits the service.
    const hosts = publicMode() ? camera.hosts : mergeHosts(camera.hosts, status.hosts, way.host)
    // Without any address, forgetting the service would lose the camera.
    const service = publicMode() ? camera.service : status.service ?? (hosts.length === 0 ? camera.service : undefined)
    const name = status.cameraName || camera.name
    if (name === camera.name && hosts.join() === camera.hosts.join() && service === camera.service) return
    const { service: _old, ...rest } = camera
    this.camera = { ...rest, name, hosts, ...(service && { service }) }
    this.onCamera(this.camera, camera)
  }
}

import { PerchApiError, PerchClient, RateLimitedError, UnauthorizedError, type Status } from './api'
import { mergeHosts, type Camera } from './cameras'
import { backoffDelay } from './whep'

export type Connection = 'connecting' | 'online' | 'offline' | 'unauthorized' | 'rate_limited'

export interface LinkState {
  connection: Connection
  /** The latest status. Null unless the camera is online, so old news is never shown as current. */
  status: Status | null
  /** Talks to the address that answered. Null while the camera can't be reached. */
  client: PerchClient | null
  /** Live video address of the same host. */
  whepUrl: string | null
}

export const STATUS_POLL_MS = 2000
/** While the page is in the background. */
export const HIDDEN_POLL_MS = 30_000
export const SEARCH_TIMEOUT_MS = 3000
/** The phone blocks an address for a minute after 5 wrong codes, so a refused code is tried rarely. */
export const REFUSED_PAUSE_MS = 60_000
/** One lost request on Wi-Fi is normal and must not blank the picture. */
const FAILURES_BEFORE_SEARCH = 2

const CONNECTING: LinkState = { connection: 'connecting', status: null, client: null, whepUrl: null }

class WrongCameraError extends PerchApiError {
  constructor() {
    super('A different camera answered.')
  }
}

const pollDelay = () => (document.hidden ? HIDDEN_POLL_MS : STATUS_POLL_MS)

const baseUrl = (host: string, port: number) => `http://${host}:${port}`

/**
 * The connection to one paired camera: finds the address that works, polls its status and starts
 * over when it stops answering. It only ever talks to addresses in the camera's own list.
 */
export class CameraLink {
  state: LinkState = CONNECTING

  private camera: Camera
  private readonly onState: (state: LinkState) => void
  private readonly onCamera: (camera: Camera) => void
  private host: string | null = null
  private failures = 0
  private searches = 0
  private timer: ReturnType<typeof setTimeout> | undefined
  /** Aborts whatever request is running; a new one is made for every step. */
  private step = new AbortController()
  private stopped = false
  /** Bumped whenever a command result is adopted, so an older poll cannot overwrite it. */
  private adopted = 0

  constructor(camera: Camera, onState: (state: LinkState) => void, onCamera: (camera: Camera) => void) {
    this.camera = camera
    this.onState = onState
    this.onCamera = onCamera
  }

  start(): void {
    void this.search()
  }

  stop(): void {
    this.stopped = true
    this.step.abort()
    clearTimeout(this.timer)
  }

  /** The page is on screen again: what it shows can be old, so ask now. */
  wake(): void {
    if (this.state.client) void this.poll()
  }

  /** Adopts a changed name or list of addresses. */
  update(camera: Camera): void {
    const sameHosts = camera.hosts.join() === this.camera.hosts.join()
    this.camera = camera
    if (sameHosts || (this.host !== null && camera.hosts.includes(this.host))) return
    // The address in use is no longer in the list, so nothing may talk to it any more.
    this.setState(CONNECTING)
    void this.search()
  }

  /** Adopts the status a command returned, so the page does not wait for the next poll. */
  applyStatus(status: Status): void {
    if (this.stopped || this.host === null || status.cameraId !== this.camera.id) return
    this.adopted++
    this.setState({ ...this.state, status })
  }

  private setState(state: LinkState): void {
    this.state = state
    this.onState(state)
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

  /** Asks every address at once and keeps the first that answers as this camera. */
  private async search(): Promise<void> {
    if (this.stopped) return
    const signal = this.newStep()
    this.host = null
    const { hosts, port, token } = this.camera
    const attempts = new AbortController()
    const cancel = () => attempts.abort()
    signal.addEventListener('abort', cancel)

    try {
      const found = await Promise.any(
        hosts.map(async host => {
          const client = new PerchClient({ controlUrl: baseUrl(host, port), token })
          const status = await this.statusFrom(client, attempts.signal, SEARCH_TIMEOUT_MS)
          return { host, client, status }
        }),
      )
      if (signal.aborted) return
      this.host = found.host
      this.searches = 0
      this.failures = 0
      const whepUrl = `${baseUrl(found.host, port)}/api/whep`
      this.setState({ connection: 'online', status: found.status, client: found.client, whepUrl })
      this.learn(found.status)
      if (!signal.aborted) this.later(pollDelay(), this.poll)
    } catch (error) {
      if (signal.aborted) return
      this.lost(error instanceof AggregateError ? error.errors : [error])
    } finally {
      signal.removeEventListener('abort', cancel)
      cancel()
    }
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
        this.setState({ connection: 'offline', status: null, client: null, whepUrl: null })
        return void this.search()
      }
    }
    if (!signal.aborted) this.later(pollDelay(), this.poll)
  }

  /** No address worked. A refused code only counts when no address accepted it. */
  private lost(errors: unknown[]): void {
    this.host = null
    const limited = errors.some(error => error instanceof RateLimitedError)
    const refused = errors.some(error => error instanceof UnauthorizedError)
    const connection = limited ? 'rate_limited' : refused ? 'unauthorized' : 'offline'
    this.setState({ connection, status: null, client: null, whepUrl: null })
    this.later(connection === 'offline' ? backoffDelay(this.searches++) : REFUSED_PAUSE_MS, this.search)
  }

  /** Keeps the saved name and addresses up to date with what the camera reports. */
  private learn(status: Status): void {
    if (this.host === null) return
    const { camera } = this
    const hosts = mergeHosts(camera.hosts, status.hosts, this.host)
    const name = status.cameraName || camera.name
    if (name === camera.name && hosts.join() === camera.hosts.join()) return
    this.camera = { ...camera, name, hosts }
    this.onCamera(this.camera)
  }
}

export type CameraFacing = 'back' | 'front'
export type VideoQuality = '720p' | '1080p' | '4K'
export type BackupState = 'disconnected' | 'connected' | 'needs_auth'
export type EventType = 'MOTION' | 'FACE_STRANGER' | 'FACE_RECOGNIZED' | 'TAMPER' | 'PET' | 'SYSTEM'

export type RecordMode = 'MOTION' | 'CONTINUOUS'
export type ClipState = 'ready' | 'recording' | 'drive_only' | 'deleted' | 'none'

export const VIDEO_QUALITIES: readonly VideoQuality[] = ['720p', '1080p', '4K']

export interface FaceBox {
  x: number
  y: number
  w: number
  h: number
}

export interface BatteryInfo {
  percent: number | null
  charging: boolean
  temperatureC: number | null
}

export interface StorageInfo {
  usedBytes: number
  limitBytes: number
  freeBytes: number
}

export interface BackupInfo {
  state: BackupState
  account: string | null
  autoUpload: boolean
  intervalMinutes: number
  pending: number
  uploaded: number
  quotaUsedBytes: number | null
  quotaTotalBytes: number | null
}

export interface Status {
  deviceName: string
  cameraId: string
  cameraName: string
  hosts: string[]
  recordMode: RecordMode
  savingClip: boolean
  viewers: number
  timestamp: number
  recording: boolean
  recordingSeconds: number
  segmentMinutes: number
  motion: boolean
  faceCount: number
  faces: FaceBox[]
  flashlight: boolean
  sirenActive: boolean
  camera: CameraFacing
  videoQuality: VideoQuality
  throttled: boolean
  battery: BatteryInfo | null
  storage: StorageInfo | null
  backup: BackupInfo | null
}

export interface PerchEvent {
  id: number
  type: EventType
  title: string
  description: string
  timestamp: number
  faceCount: number
  confidence: number
  hasSnapshot: boolean
  clipState: ClipState
  clipId: number | null
  clipStart: number | null
  clipSeconds: number | null
  clipBytes: number | null
  clipBackedUp: boolean
  driveFileId: string | null
}

export interface CameraSettings {
  cameraName: string
  recordMode: RecordMode
  motionSensitivity: number
  videoQuality: VideoQuality
  /** 0 means that clips are never deleted because of their age. */
  driveKeepDays: number
  /** 0 means no limit. */
  driveMaxGb: number
  alertsPeopleOnly: boolean
  recordAudio: boolean
  driveConnected: boolean
}

/** The two read-only settings can only be changed on the camera phone. */
export type SettingsChange = Partial<Omit<CameraSettings, 'recordAudio' | 'driveConnected'>>

export interface ClientConfig {
  controlUrl: string
  token: string
}

export interface RequestOptions {
  signal?: AbortSignal
  timeoutMs?: number
}

export const REQUEST_TIMEOUT_MS = 5000
/** Clips can take minutes, so only a download that stopped moving is given up. */
export const DOWNLOAD_STALL_MS = 20_000
export const EVENT_PAGE_SIZE = 500
const MAX_EVENT_PAGES = 20

export class PerchApiError extends Error {}

export class UnauthorizedError extends PerchApiError {
  constructor() {
    super('The camera refused the saved code.')
  }
}

export class NetworkError extends PerchApiError {
  constructor(message = 'The camera can\'t be reached.') {
    super(message)
  }
}

export class HttpError extends PerchApiError {
  readonly status: number

  constructor(status: number, message: string) {
    super(message)
    this.status = status
  }
}

/** The phone locks the client out after too many failed sign-ins in a minute. */
export class RateLimitedError extends HttpError {
  constructor() {
    super(429, 'Too many attempts. Wait a minute and try again.')
  }
}

type JsonRecord = Record<string, unknown>

const isRecord = (value: unknown): value is JsonRecord =>
  typeof value === 'object' && value !== null && !Array.isArray(value)

const numberOr = (value: unknown, fallback: number): number =>
  typeof value === 'number' && Number.isFinite(value) ? value : fallback

const numberOrNull = (value: unknown): number | null =>
  typeof value === 'number' && Number.isFinite(value) ? value : null

const stringOr = (value: unknown, fallback: string): string => (typeof value === 'string' ? value : fallback)

function normalizeFaces(value: unknown): FaceBox[] {
  if (!Array.isArray(value)) return []
  const faces: FaceBox[] = []
  for (const item of value) {
    if (!isRecord(item)) continue
    const { x, y, w, h } = item
    if ([x, y, w, h].every(n => typeof n === 'number' && Number.isFinite(n))) {
      faces.push({ x: x as number, y: y as number, w: w as number, h: h as number })
    }
  }
  return faces
}

function normalizeBattery(value: unknown): BatteryInfo | null {
  if (!isRecord(value)) return null
  return {
    percent: numberOrNull(value.percent),
    charging: value.charging === true,
    temperatureC: numberOrNull(value.temperatureC),
  }
}

function normalizeStorage(value: unknown): StorageInfo | null {
  if (!isRecord(value)) return null
  return {
    usedBytes: numberOr(value.usedBytes, 0),
    limitBytes: numberOr(value.limitBytes, 0),
    freeBytes: numberOr(value.freeBytes, 0),
  }
}

function normalizeBackup(value: unknown): BackupInfo | null {
  if (!isRecord(value)) return null
  const state: BackupState =
    value.state === 'connected' || value.state === 'needs_auth' ? value.state : 'disconnected'
  return {
    state,
    account: typeof value.account === 'string' && value.account ? value.account : null,
    autoUpload: value.autoUpload === true,
    intervalMinutes: numberOr(value.intervalMinutes, 0),
    pending: numberOr(value.pending, 0),
    uploaded: numberOr(value.uploaded, 0),
    quotaUsedBytes: numberOrNull(value.quotaUsedBytes),
    quotaTotalBytes: numberOrNull(value.quotaTotalBytes),
  }
}

/** Validates a status payload, filling safe defaults so one bad field cannot break the page. */
export function normalizeStatus(raw: unknown): Status {
  if (!isRecord(raw)) throw new TypeError('Status is not an object.')
  const faces = normalizeFaces(raw.faces)
  return {
    deviceName: stringOr(raw.deviceName, 'Phone'),
    cameraId: stringOr(raw.cameraId, ''),
    cameraName: stringOr(raw.cameraName, ''),
    hosts: Array.isArray(raw.hosts) ? raw.hosts.filter(host => typeof host === 'string') : [],
    recordMode: raw.recordMode === 'CONTINUOUS' ? 'CONTINUOUS' : 'MOTION',
    savingClip: raw.savingClip === true,
    viewers: numberOr(raw.viewers, 0),
    timestamp: numberOr(raw.timestamp, 0),
    recording: raw.recording === true,
    recordingSeconds: numberOr(raw.recordingSeconds, 0),
    segmentMinutes: numberOr(raw.segmentMinutes, 0),
    motion: raw.motion === true,
    faceCount: numberOr(raw.faceCount, faces.length),
    faces,
    flashlight: raw.flashlight === true,
    sirenActive: raw.sirenActive === true,
    camera: raw.camera === 'front' ? 'front' : 'back',
    videoQuality: VIDEO_QUALITIES.find(quality => quality === raw.videoQuality) ?? '1080p',
    throttled: raw.throttled === true,
    battery: normalizeBattery(raw.battery),
    storage: normalizeStorage(raw.storage),
    backup: normalizeBackup(raw.backup),
  }
}

const CLIP_STATES: readonly ClipState[] = ['ready', 'recording', 'drive_only', 'deleted', 'none']

function normalizeEvent(item: unknown): PerchEvent | null {
  if (!isRecord(item)) return null
  const id = numberOrNull(item.id)
  const timestamp = numberOrNull(item.timestamp)
  if (id === null || timestamp === null || typeof item.type !== 'string') return null
  const clipId = numberOrNull(item.clipId)
  const clipState = CLIP_STATES.find(state => state === item.clipState) ?? 'none'
  return {
    id,
    type: item.type as EventType,
    title: stringOr(item.title, ''),
    description: stringOr(item.description, ''),
    timestamp,
    faceCount: numberOr(item.faceCount, 0),
    confidence: numberOr(item.confidence, 0),
    hasSnapshot: item.hasSnapshot === true,
    // Without an id there is nothing to ask the phone for.
    clipState: clipState === 'ready' && clipId === null ? 'none' : clipState,
    clipId,
    clipStart: numberOrNull(item.clipStart),
    clipSeconds: numberOrNull(item.clipSeconds),
    clipBytes: numberOrNull(item.clipBytes),
    clipBackedUp: item.clipBackedUp === true,
    driveFileId: typeof item.driveFileId === 'string' && item.driveFileId ? item.driveFileId : null,
  }
}

/** Validates the events payload, dropping entries that cannot be shown. */
export function normalizeEvents(raw: unknown): PerchEvent[] {
  if (!Array.isArray(raw)) throw new TypeError('Events is not an array.')
  return raw.map(normalizeEvent).filter(event => event !== null)
}

export function normalizeSettings(raw: unknown): CameraSettings {
  if (!isRecord(raw)) throw new TypeError('Settings is not an object.')
  return {
    cameraName: stringOr(raw.cameraName, ''),
    recordMode: raw.recordMode === 'CONTINUOUS' ? 'CONTINUOUS' : 'MOTION',
    motionSensitivity: numberOr(raw.motionSensitivity, 0.7),
    videoQuality: VIDEO_QUALITIES.find(quality => quality === raw.videoQuality) ?? '1080p',
    driveKeepDays: numberOr(raw.driveKeepDays, 0),
    driveMaxGb: numberOr(raw.driveMaxGb, 0),
    alertsPeopleOnly: raw.alertsPeopleOnly === true,
    recordAudio: raw.recordAudio === true,
    driveConnected: raw.driveConnected === true,
  }
}

async function errorMessage(response: Response): Promise<string> {
  try {
    const body: unknown = await response.json()
    if (isRecord(body) && typeof body.error === 'string' && body.error) return body.error
  } catch {
    // Fall through to the generic message.
  }
  return `The camera answered with an error (${response.status}).`
}

async function failOnError(response: Response): Promise<void> {
  if (response.status === 401) throw new UnauthorizedError()
  if (response.status === 429) throw new RateLimitedError()
  if (!response.ok) throw new HttpError(response.status, await errorMessage(response))
}

const timedOut = () => new NetworkError('The camera did not answer in time.')

/** Talks to one camera phone at one address. */
export class PerchClient {
  private readonly baseUrl: string
  private readonly token: string

  constructor(config: ClientConfig) {
    this.baseUrl = config.controlUrl.replace(/\/+$/, '')
    this.token = config.token
  }

  getStatus(options?: RequestOptions): Promise<Status> {
    return this.request('GET', '/api/status', normalizeStatus, undefined, options)
  }

  /** Everything in the time range (`to` is exclusive), newest first, however many there are. */
  async getEvents(from: number, to: number, signal?: AbortSignal): Promise<PerchEvent[]> {
    const all = new Map<number, PerchEvent>()
    let end = to
    for (let page = 0; page < MAX_EVENT_PAGES; page++) {
      const path = `/api/events?limit=${EVENT_PAGE_SIZE}&from=${from}&to=${end}`
      const { events, rows } = await this.request(
        'GET',
        path,
        raw => ({ events: normalizeEvents(raw), rows: (raw as unknown[]).length }),
        undefined,
        { signal },
      )
      events.forEach(event => all.set(event.id, event))
      if (rows < EVENT_PAGE_SIZE || events.length === 0) break
      const oldest = events.reduce((min, event) => Math.min(min, event.timestamp), Infinity)
      // The same millisecond can hold more than one event, so the next page includes it again.
      if (oldest + 1 >= end) break
      end = oldest + 1
    }
    return [...all.values()].sort((a, b) => b.timestamp - a.timestamp || b.id - a.id)
  }

  /** The current version of one event, or null when the camera no longer has it. */
  async getEvent(id: number, timestamp: number, signal?: AbortSignal): Promise<PerchEvent | null> {
    const events = await this.getEvents(timestamp, timestamp + 1, signal)
    return events.find(event => event.id === id) ?? null
  }

  getSettings(): Promise<CameraSettings> {
    return this.request('GET', '/api/settings', normalizeSettings)
  }

  changeSettings(change: SettingsChange): Promise<CameraSettings> {
    return this.request('POST', '/api/settings', normalizeSettings, change)
  }

  setFlashlight(on: boolean): Promise<Status> {
    return this.request('POST', '/api/flashlight', normalizeStatus, { on })
  }

  startSiren(seconds: number): Promise<Status> {
    return this.request('POST', '/api/siren', normalizeStatus, { seconds })
  }

  stopSiren(): Promise<Status> {
    return this.request('POST', '/api/siren/stop', normalizeStatus)
  }

  flipCamera(): Promise<Status> {
    return this.request('POST', '/api/camera/flip', normalizeStatus)
  }

  getSnapshot(eventId: number, signal: AbortSignal): Promise<Blob> {
    return this.download(`/api/events/${eventId}/snapshot`, 'image/jpeg', signal)
  }

  /** `onProgress` gets the received and total bytes; the total is null when the camera did not say. */
  getClip(
    clipId: number,
    signal: AbortSignal,
    onProgress?: (received: number, total: number | null) => void,
  ): Promise<Blob> {
    return this.download(`/api/clips/${clipId}/video`, 'video/mp4', signal, onProgress)
  }

  private send(path: string, init: RequestInit): Promise<Response> {
    return fetch(`${this.baseUrl}${path}`, {
      ...init,
      headers: { ...init.headers, Authorization: `Bearer ${this.token}` },
      // A redirect must never carry the token to another address.
      redirect: 'error',
    })
  }

  /** The timeout covers the whole exchange, including reading the response body. */
  private async request<T>(
    method: 'GET' | 'POST',
    path: string,
    parse: (raw: unknown) => T,
    body?: unknown,
    { signal, timeoutMs = REQUEST_TIMEOUT_MS }: RequestOptions = {},
  ): Promise<T> {
    const controller = new AbortController()
    const cancel = () => controller.abort()
    const timer = setTimeout(cancel, timeoutMs)
    if (signal?.aborted) cancel()
    signal?.addEventListener('abort', cancel)

    try {
      let response: Response
      try {
        response = await this.send(path, {
          method,
          headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
          body: body === undefined ? undefined : JSON.stringify(body),
          signal: controller.signal,
        })
      } catch {
        throw controller.signal.aborted ? timedOut() : new NetworkError()
      }
      await failOnError(response)
      try {
        return parse(await response.json())
      } catch {
        throw controller.signal.aborted
          ? timedOut()
          : new HttpError(response.status, 'The camera sent an answer that can\'t be read.')
      }
    } finally {
      clearTimeout(timer)
      signal?.removeEventListener('abort', cancel)
    }
  }

  private async download(
    path: string,
    type: string,
    signal: AbortSignal,
    onProgress?: (received: number, total: number | null) => void,
  ): Promise<Blob> {
    const controller = new AbortController()
    const cancel = () => controller.abort()
    let timer = setTimeout(cancel, DOWNLOAD_STALL_MS)
    const moving = () => {
      clearTimeout(timer)
      timer = setTimeout(cancel, DOWNLOAD_STALL_MS)
    }
    if (signal.aborted) cancel()
    signal.addEventListener('abort', cancel)

    try {
      const response = await this.send(path, { method: 'GET', signal: controller.signal })
      await failOnError(response)
      const length = Number(response.headers.get('Content-Length'))
      const total = length > 0 ? length : null
      const chunks: Uint8Array<ArrayBuffer>[] = []
      let received = 0
      const reader = response.body?.getReader()
      while (reader) {
        const { done, value } = await reader.read()
        if (done) break
        moving()
        chunks.push(value)
        received += value.byteLength
        onProgress?.(received, total)
      }
      if (received === 0 || (total !== null && received !== total)) {
        throw new NetworkError('The download stopped early.')
      }
      return new Blob(chunks, { type })
    } catch (error) {
      if (error instanceof PerchApiError) throw error
      if (signal.aborted) throw new DOMException('Aborted', 'AbortError')
      throw controller.signal.aborted ? timedOut() : new NetworkError()
    } finally {
      clearTimeout(timer)
      signal.removeEventListener('abort', cancel)
    }
  }
}

export function describeError(error: unknown): string {
  return error instanceof PerchApiError ? error.message : 'Something went wrong.'
}

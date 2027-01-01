import { cleanService } from './cameras'
import { parseRecordings, RECORDING_LIMIT, type RecordingPage } from './recordings'
import type { Tunnel } from './tunnel'

export type { RecordingEntry, RecordingPage } from './recordings'

export type CameraFacing = 'back' | 'front'
export type VideoQuality = '720p' | '1080p' | '1440p' | '4K'
export type NightMode = 'AUTO' | 'ON' | 'OFF'
export type ObjectKind = 'person' | 'pet' | 'vehicle'
export type BackupState = 'disconnected' | 'connected' | 'needs_auth'
/** FACE_* are people that an older version of the camera app saved. */
export type EventType =
  | 'PERSON'
  | 'PET'
  | 'VEHICLE'
  | 'MOTION'
  | 'MESSAGE'
  | 'GREETING'
  | 'SYSTEM'
  | 'FACE_STRANGER'
  | 'FACE_RECOGNIZED'

export type RecordMode = 'MOTION' | 'CONTINUOUS'
export type ClipState = 'ready' | 'recording' | 'drive_only' | 'deleted' | 'none'

export const VIDEO_QUALITIES: readonly VideoQuality[] = ['720p', '1080p', '1440p', '4K']
const NIGHT_MODES: readonly NightMode[] = ['AUTO', 'ON', 'OFF']
const OBJECT_KINDS: readonly ObjectKind[] = ['person', 'pet', 'vehicle']

/** Something recognised in the picture: its top-left corner and size as fractions of the frame. */
export interface SeenObject {
  kind: ObjectKind
  x: number
  y: number
  w: number
  h: number
}

export interface CameraLimits {
  minZoom: number
  maxZoom: number
  /** Equal to `maxExposure` when this camera cannot change it. */
  minExposure: number
  maxExposure: number
  light: boolean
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
  issue?: 'full' | 'failed'
  state: BackupState
  account: string | null
  autoUpload: boolean
  intervalMinutes: number
  pending: number
  uploaded: number
  quotaUsedBytes: number | null
  quotaTotalBytes: number | null
}

export const isGuestCode = (token: string) => /^g[a-f0-9]{16}\.[A-Za-z0-9]{32}$/.test(token)

export interface Status {
  access?: 'live' | 'clips'
  deviceName: string
  cameraId: string
  cameraName: string
  hosts: string[]
  /** The Perch service that finds this camera from other networks. Null when it works at home only. */
  service: string | null
  recordMode: RecordMode
  savingClip: boolean
  viewers: number
  timestamp: number
  recording: boolean
  recordingSeconds: number
  /** Automatic restart attempts since the camera service started. */
  autoRestarts?: number
  lastAutoRestart?: 'camera_closed' | 'frames_stalled' | 'recording_stalled' | null
  segmentMinutes: number
  motion: boolean
  people: number
  objects: SeenObject[]
  flashlight: boolean
  sirenActive: boolean
  camera: CameraFacing
  /** What is recorded now. It can be lower than the setting. */
  videoQuality: VideoQuality
  supportedQualities: VideoQuality[]
  paused: boolean
  cameraUnavailable?: boolean
  recordingGap?: boolean
  /** It is dark and the camera works with its night settings. */
  night: boolean
  zoom: number
  exposure: number
  limits: CameraLimits
  canHear: boolean
  /** Somebody listens or talks now. */
  inCall: boolean
  /** The phone says a message now. */
  speaking: boolean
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
  people: number
  /** The same visit as an event before it. */
  ongoing: boolean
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
  motionDetection: boolean
  motionSensitivity: number
  objectDetection: boolean
  videoQuality: VideoQuality
  nightMode: NightMode
  nightLight: boolean
  /** 0 means that clips are never deleted because of their age. */
  driveKeepDays: number
  /** 0 means no limit. */
  driveMaxGb: number
  maxStorageGb: number
  alertsPeopleOnly: boolean
  cameraNotifications: boolean
  recordAudio: boolean
  viewersCanHear: boolean
  speakerVolume: number
  greeting: boolean
  greetingDelaySeconds: number
  greetingMessageId: string
  takeMessages: boolean
  micAllowed: boolean
  driveConnected: boolean
}

/** The two read-only settings can only be changed on the camera phone. */
export type SettingsChange = Partial<Omit<CameraSettings, 'micAllowed' | 'driveConnected'>>

/** Something the camera phone can say. */
export interface StoredMessage {
  id: string
  name: string
  /** Null for a recorded voice. */
  text: string | null
  seconds: number
}

export const MAX_MESSAGES = 30
export const MAX_MESSAGE_LENGTH = 300

export interface CameraChange {
  zoom?: number
  exposure?: number
  focus?: { x: number; y: number }
}

export interface ClientConfig {
  controlUrl: string
  token: string
  /** A local address is trusted only until the browser reports a network change. */
  networkSignal?: AbortSignal
  /** Replaces the browser's own fetch when the camera is on another network. */
  fetch?: typeof fetch | Tunnel['fetch']
}

export interface RequestOptions {
  signal?: AbortSignal
  timeoutMs?: number
}

export const REQUEST_TIMEOUT_MS = 5000
/** Clips can take minutes, so only a download that stopped moving is given up. */
export const DOWNLOAD_STALL_MS = 20_000
export const MAX_CLIP_BYTES = 300 * 1024 * 1024
/** The camera sends a sign of life about every 50 seconds. */
export const STREAM_SILENCE_MS = 120_000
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

function normalizeObjects(value: unknown): SeenObject[] {
  if (!Array.isArray(value)) return []
  const objects: SeenObject[] = []
  for (const item of value) {
    if (!isRecord(item)) continue
    const { x, y, w, h } = item
    const kind = OBJECT_KINDS.find(known => known === item.kind)
    if (kind && [x, y, w, h].every(n => typeof n === 'number' && Number.isFinite(n))) {
      objects.push({ kind, x: x as number, y: y as number, w: w as number, h: h as number })
    }
  }
  return objects
}

const toQuality = (value: unknown): VideoQuality => VIDEO_QUALITIES.find(quality => quality === value) ?? '1080p'

/** A camera that does not report its limits gets none of the controls that need them. */
function normalizeLimits(value: unknown): CameraLimits {
  const limits = isRecord(value) ? value : {}
  return {
    minZoom: numberOr(limits.minZoom, 1) || 1,
    maxZoom: numberOr(limits.maxZoom, 1) || 1,
    minExposure: numberOr(limits.minExposure, 0),
    maxExposure: numberOr(limits.maxExposure, 0),
    light: limits.light === true,
  }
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
    ...(value.issue === 'full' || value.issue === 'failed' ? { issue: value.issue } : {}),
    quotaUsedBytes: numberOrNull(value.quotaUsedBytes),
    quotaTotalBytes: numberOrNull(value.quotaTotalBytes),
  }
}

/** Validates a status payload, filling safe defaults so one bad field cannot break the page. */
export function normalizeStatus(raw: unknown): Status {
  if (!isRecord(raw)) throw new TypeError('Status is not an object.')
  const objects = normalizeObjects(raw.objects)
  const { autoRestarts, lastAutoRestart } = raw
  const ownerWaiting = raw.access !== 'live' && raw.access !== 'clips' &&
    raw.paused !== true && raw.recording !== true
  return {
    ...(raw.access === 'live' || raw.access === 'clips' ? { access: raw.access } : {}),
    deviceName: stringOr(raw.deviceName, 'Phone'),
    cameraId: stringOr(raw.cameraId, ''),
    cameraName: stringOr(raw.cameraName, ''),
    hosts: Array.isArray(raw.hosts) ? raw.hosts.filter(host => typeof host === 'string') : [],
    service: cleanService(raw.service),
    recordMode: raw.recordMode === 'CONTINUOUS' ? 'CONTINUOUS' : 'MOTION',
    savingClip: raw.savingClip === true,
    viewers: numberOr(raw.viewers, 0),
    timestamp: numberOr(raw.timestamp, 0),
    recording: raw.recording === true,
    cameraUnavailable: ownerWaiting && raw.cameraUnavailable === true,
    recordingGap: ownerWaiting && raw.recordingGap === true && raw.cameraUnavailable !== true,
    recordingSeconds: numberOr(raw.recordingSeconds, 0),
    ...(typeof autoRestarts === 'number' && Number.isSafeInteger(autoRestarts) && autoRestarts >= 0
      ? { autoRestarts }
      : {}),
    ...(lastAutoRestart === undefined ? {} : {
      lastAutoRestart: lastAutoRestart === 'camera_closed' || lastAutoRestart === 'frames_stalled'
        || lastAutoRestart === 'recording_stalled' ? lastAutoRestart : null,
    }),
    segmentMinutes: numberOr(raw.segmentMinutes, 0),
    motion: raw.motion === true,
    people: numberOr(raw.people, objects.filter(({ kind }) => kind === 'person').length),
    objects,
    flashlight: raw.flashlight === true,
    sirenActive: raw.sirenActive === true,
    camera: raw.camera === 'front' ? 'front' : 'back',
    videoQuality: toQuality(raw.videoQuality),
    supportedQualities: Array.isArray(raw.supportedQualities)
      ? VIDEO_QUALITIES.filter(quality => (raw.supportedQualities as unknown[]).includes(quality))
      : [],
    paused: raw.paused === true,
    night: raw.night === true,
    zoom: numberOr(raw.zoom, 1),
    exposure: numberOr(raw.exposure, 0),
    limits: normalizeLimits(raw.limits),
    canHear: raw.canHear === true,
    inCall: raw.inCall === true,
    speaking: raw.speaking === true,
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
    people: numberOr(item.people, 0),
    ongoing: item.ongoing === true,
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

/** Older cameras include owner backup details in family event lists. */
function familyEvent(event: PerchEvent): PerchEvent {
  const local = { ...event, driveFileId: null, clipBackedUp: false }
  if (event.clipState === 'ready' || event.clipState === 'recording') return local
  return { ...local, clipState: 'none', clipId: null, clipStart: null, clipSeconds: null, clipBytes: null }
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
    motionDetection: raw.motionDetection !== false,
    motionSensitivity: numberOr(raw.motionSensitivity, 0.7),
    objectDetection: raw.objectDetection !== false,
    videoQuality: toQuality(raw.videoQuality),
    nightMode: NIGHT_MODES.find(mode => mode === raw.nightMode) ?? 'AUTO',
    nightLight: raw.nightLight === true,
    driveKeepDays: numberOr(raw.driveKeepDays, 0),
    driveMaxGb: numberOr(raw.driveMaxGb, 0),
    maxStorageGb: numberOr(raw.maxStorageGb, 8),
    alertsPeopleOnly: raw.alertsPeopleOnly === true,
    cameraNotifications: raw.cameraNotifications !== false,
    recordAudio: raw.recordAudio === true,
    viewersCanHear: raw.viewersCanHear === true,
    speakerVolume: numberOr(raw.speakerVolume, 80),
    greeting: raw.greeting === true,
    greetingDelaySeconds: numberOr(raw.greetingDelaySeconds, 15),
    greetingMessageId: stringOr(raw.greetingMessageId, ''),
    takeMessages: raw.takeMessages === true,
    micAllowed: raw.micAllowed === true,
    driveConnected: raw.driveConnected === true,
  }
}

function normalizeMessage(raw: unknown): StoredMessage | null {
  if (!isRecord(raw) || typeof raw.id !== 'string' || !raw.id) return null
  const text = typeof raw.text === 'string' ? raw.text : null
  return { id: raw.id, name: stringOr(raw.name, '') || text || 'Message', text, seconds: numberOr(raw.seconds, 0) }
}

export function normalizeMessages(raw: unknown): StoredMessage[] {
  if (!Array.isArray(raw)) throw new TypeError('Messages is not an array.')
  return raw.map(normalizeMessage).filter(message => message !== null)
}

/**
 * Reads server-sent events from pieces of text that can end anywhere. Returns the events that each
 * piece completed; lines that are not an event, such as the sign of life, are skipped.
 */
export function eventReader(): (text: string) => PerchEvent[] {
  let rest = ''
  return text => {
    const lines = (rest + text).split(/\r?\n/)
    rest = lines.pop() ?? ''
    return lines.flatMap(line => {
      if (!line.startsWith('data:')) return []
      try {
        return normalizeEvents([JSON.parse(line.slice(5))])
      } catch {
        return []
      }
    })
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

export interface Proof {
  cameraId: string
  proof: string
}

const readProof = (raw: unknown): Proof | null =>
  isRecord(raw) && typeof raw.proof === 'string' && /^[0-9a-f]{64}$/.test(raw.proof)
    ? { cameraId: stringOr(raw.cameraId, ''), proof: raw.proof }
    : null

const timedOut = () => new NetworkError('The camera did not answer in time.')

/** Keep all cancellations active through the response body, even without AbortSignal.any. */
export function requestAbort(...signals: (AbortSignal | undefined)[]) {
  const controller = new AbortController()
  const cancel = () => controller.abort()
  if (signals.some(signal => signal?.aborted)) cancel()
  else for (const signal of signals) signal?.addEventListener('abort', cancel)
  const detach = () => {
    for (const signal of signals) signal?.removeEventListener('abort', cancel)
  }
  return { signal: controller.signal, cancel, detach }
}

/** Talks to one camera phone at one address. */
export class PerchClient {
  readonly networkSignal?: AbortSignal
  private readonly baseUrl: string
  private readonly token: string
  private readonly fetch: ClientConfig['fetch']

  constructor(config: ClientConfig, private readonly lifetime = new AbortController()) {
    this.networkSignal = config.networkSignal
    this.fetch = config.fetch
    this.baseUrl = config.controlUrl.replace(/\/+$/, '')
    this.token = config.token
  }

  /** A retired client cannot be reused, even if its address and code come back. */
  get signal(): AbortSignal {
    return this.lifetime.signal
  }

  get inactive(): boolean {
    return this.signal.aborted || !!this.networkSignal?.aborted
  }

  retire(): void {
    this.lifetime.abort()
  }

  private readonly readStatus = (raw: unknown): Status => {
    const status = normalizeStatus(raw)
    if (!isGuestCode(this.token)) return status
    // Legacy phones may omit access and include the owner's backup details.
    return { ...status, access: status.access ?? 'live', backup: null, cameraUnavailable: false, recordingGap: false }
  }

  getStatus(options?: RequestOptions): Promise<Status> {
    return this.request('GET', '/api/status', this.readStatus, undefined, options)
  }

  async getRecordings(before: number | null, signal?: AbortSignal): Promise<RecordingPage> {
    if (isGuestCode(this.token)) throw new HttpError(403, 'Only the owner can view recordings.')
    if (before !== null && (!Number.isSafeInteger(before) || before <= 0)) {
      throw new RangeError('Invalid recording cursor.')
    }
    signal?.throwIfAborted()
    const path = `/api/recordings?limit=${RECORDING_LIMIT}` + (before === null ? '' : `&before=${before}`)
    try {
      return await this.request('GET', path, raw => parseRecordings(raw, before), undefined, { signal })
    } finally {
      signal?.throwIfAborted()
    }
  }

  /** Everything in the time range (`to` is exclusive), newest first, however many there are. */
  async getEvents(from: number, to: number, signal?: AbortSignal): Promise<PerchEvent[]> {
    const guest = isGuestCode(this.token)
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
      events.forEach(event => all.set(event.id, guest ? familyEvent(event) : event))
      if (rows < EVENT_PAGE_SIZE || events.length === 0) break
      const oldest = events.reduce((min, event) => Math.min(min, event.timestamp), Infinity)
      // The same millisecond can hold more than one event, so the next page includes it again.
      if (oldest + 1 >= end) break
      end = oldest + 1
    }
    return [...all.values()].sort((a, b) => b.timestamp - a.timestamp || b.id - a.id)
  }

  /** What the device at this address makes of `challenge`. The access code is not sent. */
  async getProof(challenge: string, { signal, timeoutMs }: RequestOptions = {}): Promise<Proof | null> {
    const open = new PerchClient({
      controlUrl: this.baseUrl, token: '', fetch: this.fetch, networkSignal: this.networkSignal,
    }, this.lifetime)
    const guest = isGuestCode(this.token) ? '&guest=' + this.token.split('.')[0] : ''
    return open.request('GET', `/api/hello?challenge=${challenge}${guest}`, readProof, undefined, { signal, timeoutMs })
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
    return this.request('POST', '/api/flashlight', this.readStatus, { on })
  }

  startSiren(seconds: number): Promise<Status> {
    return this.request('POST', '/api/siren', this.readStatus, { seconds })
  }

  stopSiren(): Promise<Status> {
    return this.request('POST', '/api/siren/stop', this.readStatus)
  }

  flipCamera(): Promise<Status> {
    return this.request('POST', '/api/camera/flip', this.readStatus)
  }

  adjustCamera(change: CameraChange): Promise<Status> {
    return this.request('POST', '/api/camera', this.readStatus, change)
  }

  restartCamera(): Promise<Status> {
    return this.request('POST', '/api/camera/restart', this.readStatus)
  }

  setRecording(on: boolean): Promise<Status> {
    return this.request('POST', '/api/recording', this.readStatus, { on })
  }

  getMessages(): Promise<StoredMessage[]> {
    return this.request('GET', '/api/messages', normalizeMessages)
  }

  addMessage(text: string): Promise<void> {
    return this.request('POST', '/api/messages', () => undefined, { text })
  }

  deleteMessage(id: string): Promise<void> {
    return this.request('DELETE', `/api/messages/${encodeURIComponent(id)}`, () => undefined)
  }

  playMessage(id: string): Promise<void> {
    return this.request('POST', `/api/messages/${encodeURIComponent(id)}/play`, () => undefined)
  }

  /** The phone says it once and does not keep it. */
  say(text: string): Promise<void> {
    return this.request('POST', '/api/say', () => undefined, { text })
  }

  getMessageAudio(id: string, signal: AbortSignal): Promise<Blob> {
    return this.download(`/api/messages/${encodeURIComponent(id)}/audio`, 'audio/mp4', signal)
  }

  getVisitorAudio(eventId: number, signal: AbortSignal): Promise<Blob> {
    return this.download(`/api/events/${eventId}/audio`, 'audio/mp4', signal)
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

  /**
   * Hands over new events as they happen, until the connection ends. Always rejects: the camera
   * never ends it by itself. The events come without their clip.
   */
  async streamEvents(signal: AbortSignal, onOpen: () => void, onEvent: (event: PerchEvent) => void): Promise<never> {
    const { signal: active, cancel, detach } = requestAbort(signal, this.networkSignal, this.signal)
    let timer = setTimeout(cancel, REQUEST_TIMEOUT_MS)
    try {
      const response = await this.send('/api/events/stream', { method: 'GET', signal: active })
      await failOnError(response)
      if (active.aborted) throw new NetworkError()
      onOpen()
      const read = eventReader()
      const decoder = new TextDecoder()
      const reader = response.body?.getReader()
      while (reader) {
        clearTimeout(timer)
        timer = setTimeout(cancel, STREAM_SILENCE_MS)
        const { done, value } = await reader.read()
        if (done || active.aborted) break
        for (const event of read(decoder.decode(value, { stream: true }))) {
          if (active.aborted) throw new NetworkError()
          onEvent(event)
        }
      }
      throw new NetworkError()
    } catch (error) {
      throw error instanceof PerchApiError ? error : new NetworkError()
    } finally {
      clearTimeout(timer)
      detach()
      cancel()
    }
  }

  private send(path: string, init: RequestInit): Promise<Response> {
    // Old callbacks can still run before React replaces the controls.
    if (this.inactive || init.signal?.aborted) throw new NetworkError()
    const send: Tunnel['fetch'] = this.fetch ?? fetch
    return send(`${this.baseUrl}${path}`, {
      ...init,
      headers: this.token ? { ...init.headers, Authorization: `Bearer ${this.token}` } : init.headers,
      // A redirect must never carry the token to another address.
      redirect: 'error',
    })
  }

  /** The timeout covers the whole exchange, including reading the response body. */
  private async request<T>(
    method: 'GET' | 'POST' | 'DELETE',
    path: string,
    parse: (raw: unknown) => T,
    body?: unknown,
    { signal, timeoutMs = REQUEST_TIMEOUT_MS }: RequestOptions = {},
  ): Promise<T> {
    const { signal: active, cancel, detach } = requestAbort(signal, this.networkSignal, this.signal)
    const timer = setTimeout(cancel, timeoutMs)

    try {
      let response: Response
      try {
        response = await this.send(path, {
          method,
          headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
          body: body === undefined ? undefined : JSON.stringify(body),
          signal: active,
        })
      } catch {
        throw active.aborted ? timedOut() : new NetworkError()
      }
      await failOnError(response)
      try {
        const raw = await response.json()
        if (active.aborted) throw timedOut()
        return parse(raw)
      } catch {
        throw active.aborted
          ? timedOut()
          : new HttpError(response.status, 'The camera sent an answer that can\'t be read.')
      }
    } finally {
      clearTimeout(timer)
      detach()
    }
  }

  private async download(
    path: string,
    type: string,
    signal: AbortSignal,
    onProgress?: (received: number, total: number | null) => void,
  ): Promise<Blob> {
    const { signal: active, cancel, detach } = requestAbort(signal, this.networkSignal, this.signal)
    let timer = setTimeout(cancel, DOWNLOAD_STALL_MS)
    const moving = () => {
      clearTimeout(timer)
      timer = setTimeout(cancel, DOWNLOAD_STALL_MS)
    }
    try {
      const response = await this.send(path, { method: 'GET', signal: active })
      await failOnError(response)
      const length = Number(response.headers.get('Content-Length'))
      const total = length > 0 ? length : null
      const limit = type === 'video/mp4' ? MAX_CLIP_BYTES : Infinity
      const reader = response.body?.getReader()
      const tooLarge = (): never => {
        cancel()
        void reader?.cancel().catch(() => {})
        throw new NetworkError('The recording is too large to download.')
      }
      if (length > limit) tooLarge()
      const chunks: Uint8Array<ArrayBuffer>[] = []
      let received = 0
      while (reader) {
        const { done, value } = await reader.read()
        if (active.aborted) throw timedOut()
        if (done) break
        if (received + value.byteLength > limit) tooLarge()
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
      if (signal.aborted) throw new DOMException('Aborted', 'AbortError')
      if (error instanceof PerchApiError) throw error
      throw active.aborted ? timedOut() : new NetworkError()
    } finally {
      clearTimeout(timer)
      detach()
    }
  }
}

export function describeError(error: unknown): string {
  return error instanceof PerchApiError ? error.message : 'Something went wrong.'
}

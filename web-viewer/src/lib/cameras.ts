/** A camera phone this browser may watch. `token` gives full access to it. */
export interface Camera {
  id: string
  name: string
  port: number
  token: string
  /** Addresses the phone can be reached on. The token is never sent anywhere else. */
  hosts: string[]
  /** The Perch service that finds this camera from other networks. */
  service?: string
}

/** Name and address refreshes can keep a working connection. */
export const pairingKey = ({ id, port, token, service }: Camera) => JSON.stringify([id, port, token, service])

export const STORAGE_KEY = 'perch.viewer.cameras.v2'
export const MODE_KEY = 'perch.viewer.mode'
/** The single-camera settings of earlier versions. They hold a token, so they are deleted. */
const OLD_STORAGE_KEY = 'perch.viewer.config.v1'

export const MAX_HOSTS = 8
const PREFIX = 'perch1.'
const MAX_CODE_LENGTH = 4000
const MAX_NAME_LENGTH = 40
const FALLBACK_NAME = 'Camera'

const ID = /^[A-Za-z0-9-]{1,64}$/
const TOKEN = /^[\x21-\x7E]{8,200}$/
const HOST_LABEL = /^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$/

const HTTPS_SERVICE = /^https:\/\/[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(:\d{1,5})?$/
/** This computer or phone itself, and the computer that runs an Android emulator. */
const LOCAL_SERVICE = /^http:\/\/(localhost|127\.0\.0\.1|10\.0\.2\.2)(:\d{1,5})?$/

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value)

/** Accepts a plain IPv4 address or hostname: no port, path, sign-in or IPv6. */
export function isHost(host: unknown): host is string {
  if (typeof host !== 'string' || host.length > 253) return false
  if (!host.split('.').every(label => HOST_LABEL.test(label))) return false
  try {
    // A browser rewrites numeric names such as 2130706433 or 0x7f.1 into another address.
    return new URL(`http://${host}/`).hostname === host.toLowerCase()
  } catch {
    return false
  }
}

/** Accepts the address of a Perch service. Anything else is null. */
export function cleanService(raw: unknown): string | null {
  if (typeof raw !== 'string' || raw.length > 300) return null
  const address = raw.trim().replace(/\/+$/, '')
  return HTTPS_SERVICE.test(address) || LOCAL_SERVICE.test(address) ? address : null
}

/** Null when nothing readable is left. */
export function cleanName(raw: unknown): string | null {
  if (typeof raw !== 'string') return null
  const printable = raw.replace(/[\u0000-\u001F\u007F-\u009F]/g, '').trim()
  return Array.from(printable).slice(0, MAX_NAME_LENGTH).join('').trim() || null
}

function parseCamera(raw: unknown): Camera | null {
  if (!isRecord(raw)) return null
  const { id, token, port, hosts } = raw
  if (typeof id !== 'string' || !ID.test(id)) return null
  if (typeof token !== 'string' || !TOKEN.test(token)) return null
  if (typeof port !== 'number' || !Number.isInteger(port) || port < 1 || port > 65535) return null
  const service = cleanService(raw.service)
  if (!Array.isArray(hosts) || hosts.length > MAX_HOSTS || !hosts.every(isHost)) return null
  if (hosts.length === 0 && !service) return null
  const unique = [...new Set(hosts.map(host => host.toLowerCase()))]
  return { id, name: cleanName(raw.name) ?? FALLBACK_NAME, port, token, hosts: unique, ...(service && { service }) }
}

/** Reads the text of a pairing code (see docs/CONTROL_API.md). Null when it is not complete and valid. */
export function parsePairingCode(text: string): Camera | null {
  const code = text.replace(/\s+/g, '')
  if (!code.startsWith(PREFIX) || code.length > MAX_CODE_LENGTH) return null
  const encoded = code.slice(PREFIX.length)
  if (!/^[A-Za-z0-9_-]+$/.test(encoded)) return null
  try {
    const binary = atob(encoded.replace(/-/g, '+').replace(/_/g, '/'))
    const bytes = Uint8Array.from(binary, char => char.charCodeAt(0))
    const json: unknown = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes))
    return isRecord(json) && json.v === 1 ? parseCamera(json) : null
  } catch {
    return null
  }
}

/** Adds a camera, or replaces the one with the same id in place. */
export function withCamera(cameras: Camera[], camera: Camera): Camera[] {
  return cameras.some(item => item.id === camera.id)
    ? cameras.map(item => (item.id === camera.id ? camera : item))
    : [...cameras, camera]
}

/**
 * The addresses to keep after a camera reported its own list. The address that just answered stays
 * even when the phone does not know it, for example a hostname or a forwarded address.
 */
export function mergeHosts(current: string[], reported: string[], working: string | null): string[] {
  const valid = reported.filter(isHost).map(host => host.toLowerCase())
  if (valid.length === 0) return current
  const next = [...new Set(valid)].slice(0, MAX_HOSTS)
  if (working !== null && !next.includes(working)) next.splice(Math.min(next.length, MAX_HOSTS - 1), 1, working)
  return next
}

function storage(): Storage | null {
  try {
    return globalThis.localStorage ?? null
  } catch {
    return null
  }
}

export function parseStoredCameras(value: string | null): Camera[] {
  try {
    const parsed: unknown = JSON.parse(value ?? '[]')
    if (!Array.isArray(parsed)) return []
    return parsed
      .map(parseCamera)
      .filter(camera => camera !== null)
      .reduce<Camera[]>(withCamera, [])
  } catch {
    return []
  }
}

export function loadCameras(key = STORAGE_KEY): Camera[] {
  try {
    const store = storage()
    if (key === STORAGE_KEY) store?.removeItem(OLD_STORAGE_KEY)
    return parseStoredCameras(store?.getItem(key) ?? null)
  } catch {
    return []
  }
}

/** Returns false when the browser refuses to keep it (private mode, blocked storage, quota). */
export function saveCameras(cameras: Camera[], key = STORAGE_KEY): boolean {
  try {
    const store = storage()
    if (!store) return false
    store.setItem(key, JSON.stringify(cameras))
    return true
  } catch {
    return false
  }
}

export type Mode = 'wall' | 'day' | 'health'

export function loadMode(): Mode {
  try {
    const mode = storage()?.getItem(MODE_KEY)
    return mode === 'day' || mode === 'health' ? mode : 'wall'
  } catch {
    return 'wall'
  }
}

export function saveMode(mode: Mode): void {
  try {
    storage()?.setItem(MODE_KEY, mode)
  } catch {
    // Only a convenience: the page still works without it.
  }
}

const BOXES_KEY = 'perch.viewer.boxes'

/** Boxes around recognised people, pets and vehicles. On until somebody turns them off. */
export function loadBoxes(): boolean {
  try {
    return storage()?.getItem(BOXES_KEY) !== 'off'
  } catch {
    return true
  }
}

export function saveBoxes(on: boolean): void {
  try {
    storage()?.setItem(BOXES_KEY, on ? 'on' : 'off')
  } catch {
    // Only a convenience: the page still works without it.
  }
}

import type { BackupInfo, CameraSettings, PerchEvent, Status, StoredMessage } from '../lib/api'
import type { Camera } from '../lib/cameras'

export function makeCamera(overrides: Partial<Camera> = {}): Camera {
  return { id: 'cam-1', name: 'Front door', port: 8080, token: 'secret-token', hosts: ['192.168.1.50'], ...overrides }
}

/** The text a camera phone puts in its pairing code. */
export function pairingCode(value: unknown): string {
  const bytes = new TextEncoder().encode(JSON.stringify(value))
  const base64 = btoa(String.fromCharCode(...bytes))
  return `perch1.${base64.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')}`
}

export function makeSettings(overrides: Partial<CameraSettings> = {}): CameraSettings {
  return {
    cameraName: 'Front door',
    recordMode: 'MOTION',
    motionDetection: true,
    motionSensitivity: 0.7,
    objectDetection: true,
    videoQuality: '1080p',
    nightMode: 'AUTO',
    nightLight: false,
    driveKeepDays: 14,
    driveMaxGb: 10,
    maxStorageGb: 8,
    alertsPeopleOnly: true,
    cameraNotifications: true,
    recordAudio: false,
    viewersCanHear: true,
    speakerVolume: 80,
    greeting: false,
    greetingDelaySeconds: 15,
    greetingMessageId: 'hello',
    takeMessages: false,
    micAllowed: true,
    driveConnected: true,
    ...overrides
  }
}

export function makeBackup(overrides: Partial<BackupInfo> = {}): BackupInfo {
  return {
    state: 'connected',
    account: 'owner@example.com',
    autoUpload: true,
    intervalMinutes: 15,
    pending: 2,
    uploaded: 40,
    quotaUsedBytes: 4 * 1024 ** 3,
    quotaTotalBytes: 16 * 1024 ** 3,
    ...overrides
  }
}

export function makeStatus(overrides: Partial<Status> = {}): Status {
  return {
    deviceName: 'Test Phone',
    cameraId: 'cam-1',
    cameraName: 'Front door',
    hosts: ['192.168.1.50'],
    service: null,
    recordMode: 'MOTION',
    savingClip: false,
    viewers: 0,
    timestamp: 1_730_000_000_000,
    recording: true,
    cameraUnavailable: false,
    recordingGap: false,
    recordingSeconds: 252,
    segmentMinutes: 5,
    motion: false,
    people: 0,
    objects: [],
    flashlight: false,
    sirenActive: false,
    camera: 'back',
    videoQuality: '1080p',
    supportedQualities: ['720p', '1080p', '1440p', '4K'],
    paused: false,
    night: false,
    zoom: 1,
    exposure: 0,
    limits: { minZoom: 1, maxZoom: 8, minExposure: -12, maxExposure: 12, light: true },
    canHear: true,
    inCall: false,
    speaking: false,
    throttled: false,
    battery: { percent: 87, charging: true, temperatureC: 31.27 },
    storage: { usedBytes: 2 * 1024 ** 3, limitBytes: 8 * 1024 ** 3, freeBytes: 20 * 1024 ** 3 },
    backup: makeBackup(),
    ...overrides
  }
}

export function makeMessage(overrides: Partial<StoredMessage> = {}): StoredMessage {
  return { id: 'hello', name: 'Hello. How can I help you?', text: 'Hello. How can I help you?', seconds: 0, ...overrides }
}

export function makeEvent(overrides: Partial<PerchEvent> = {}): PerchEvent {
  return {
    id: 1,
    type: 'MOTION',
    title: 'Motion Detected',
    description: 'Movement in the hallway',
    timestamp: Date.now(),
    people: 0,
    ongoing: false,
    hasSnapshot: false,
    clipState: 'none',
    clipId: null,
    clipStart: null,
    clipSeconds: null,
    clipBytes: null,
    clipBackedUp: false,
    driveFileId: null,
    ...overrides
  }
}

export function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers }
  })
}

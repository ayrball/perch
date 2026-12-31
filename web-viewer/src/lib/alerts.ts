import type { PerchEvent } from './api'
import { eventKind, eventLabel } from './day'

export type AlertChoice = 'all' | 'people' | 'off'

export interface AlertSettings {
  choice: AlertChoice
  /** Also show a notification of the system, for when the page is in the background. */
  system: boolean
}

export type AlertChange = { choice: AlertChoice; system?: never } | { system: boolean; choice?: never }

export const ALERTS_KEY = 'perch.viewer.alerts'
const DEFAULTS: AlertSettings = { choice: 'people', system: false }

/** A missing key means reset. A blocked read must leave the viewer's choices alone. */
export function readAlertValue(): string | null | undefined {
  try {
    return localStorage.getItem(ALERTS_KEY)
  } catch {
    return undefined
  }
}

/** Keep the saved switch separate from permission and failures in this viewer. */
export function parseAlerts(value: string | null): AlertSettings {
  try {
    const saved: unknown = JSON.parse(value ?? 'null')
    if (typeof saved !== 'object' || saved === null) return DEFAULTS
    const { choice, system } = saved as Record<string, unknown>
    return {
      choice: choice === 'all' || choice === 'off' ? choice : 'people',
      system: system === true,
    }
  } catch {
    return DEFAULTS
  }
}

export function loadAlerts(saved = parseAlerts(readAlertValue() ?? null)): AlertSettings {
  try {
    return { choice: saved.choice, system: saved.system && canNotify() && Notification.permission === 'granted' }
  } catch {
    return { choice: saved.choice, system: false }
  }
}

export function saveAlerts(settings: AlertSettings): string | undefined {
  try {
    // Even All → Off → All must change the stored text. Plain HTTP may lack randomUUID.
    const revision = globalThis.crypto?.randomUUID?.() ?? `${Math.random()}-${Math.random()}`
    const value = JSON.stringify({ choice: settings.choice, system: settings.system, revision })
    localStorage.setItem(ALERTS_KEY, value)
    return value
  } catch {
    // The choice still counts until the page closes.
  }
}

/** A greeting is the answer to a person who was already announced, and so is the rest of a visit. */
export function isWanted(event: PerchEvent, choice: AlertChoice): boolean {
  const kind = eventKind(event)
  if (choice === 'off' || event.ongoing || kind === 'greeting') return false
  return choice === 'all' || kind === 'person' || kind === 'message' || kind === 'system'
}

export function alertText(event: PerchEvent, cameraName: string): string {
  return `${eventLabel(event)}, ${cameraName}`
}

/** Browsers only offer notifications to pages on https or localhost. */
export const canNotify = (): boolean => window.isSecureContext === true && 'Notification' in window

const MOST_NOTIFICATIONS = 8

/** One viewer owns these handles. The pairing signal survives ordinary stream reconnects. */
export function createNotifications() {
  const active = new Map<string, () => void>()

  function notify(title: string, body: string, tag: string, signal: AbortSignal, onOpen: () => void): boolean {
    if (signal.aborted) return false
    active.get(tag)?.()
    let notification: Notification
    try {
      if (Notification.permission !== 'granted') return false
      notification = new Notification(title, { body, tag })
    } catch {
      // Chrome on Android can offer notifications but refuse the constructor.
      return false
    }

    function detach() {
      // The browser may have queued a click or close before we replaced this tag.
      if (active.get(tag) !== close) return false
      active.delete(tag)
      signal.removeEventListener('abort', close)
      notification.onclick = notification.onclose = notification.onerror = null
      return true
    }

    function close() {
      if (!detach()) return
      try {
        notification.close()
      } catch {
        // The browser can keep the notice, but it can no longer open this viewer.
      }
    }

    active.set(tag, close)
    signal.addEventListener('abort', close)
    notification.onclose = notification.onerror = detach
    notification.onclick = () => {
      if (active.get(tag) !== close || signal.aborted) return
      close()
      onOpen()
    }
    if (active.size > MOST_NOTIFICATIONS) active.values().next().value?.()
    return true
  }

  return { notify, clear: () => active.forEach(close => close()) }
}

import type { PerchEvent } from './api'
import { eventKind, eventLabel } from './day'

export type AlertChoice = 'all' | 'people' | 'off'

export interface AlertSettings {
  choice: AlertChoice
  /** Also show a notification of the system, for when the page is in the background. */
  system: boolean
}

export const ALERTS_KEY = 'perch.viewer.alerts'
const DEFAULTS: AlertSettings = { choice: 'people', system: false }

export function loadAlerts(): AlertSettings {
  try {
    const saved: unknown = JSON.parse(localStorage.getItem(ALERTS_KEY) ?? 'null')
    if (typeof saved !== 'object' || saved === null) return DEFAULTS
    const { choice, system } = saved as Record<string, unknown>
    return {
      choice: choice === 'all' || choice === 'off' ? choice : 'people',
      system: system === true && canNotify() && Notification.permission === 'granted',
    }
  } catch {
    return DEFAULTS
  }
}

export function saveAlerts(settings: AlertSettings): void {
  try {
    localStorage.setItem(ALERTS_KEY, JSON.stringify(settings))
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

/** False when this browser can't show it. Chrome on Android has the class but refuses to use it. */
export function notify(title: string, body: string, tag: string, onOpen: () => void): boolean {
  try {
    const notification = new Notification(title, { body, tag })
    notification.onclick = () => {
      window.focus()
      notification.close()
      onOpen()
    }
    return true
  } catch {
    return false
  }
}

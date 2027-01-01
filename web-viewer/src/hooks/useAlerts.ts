import { useCallback, useLayoutEffect, useRef, useState } from 'react'
import type { Toast } from '../components/Toasts'
import {
  ALERTS_KEY, alertText, createNotifications, isWanted, loadAlerts, parseAlerts, readAlertValue, saveAlerts, type AlertChange,
} from '../lib/alerts'
import { formatTime } from '../lib/format'

const MOST_TOASTS = 3

function viewerState(value: string | null, failed = false, preferences = parseAlerts(value)) {
  const settings = failed ? { ...preferences, system: false } : loadAlerts(preferences)
  return { value, preferences, failed, settings }
}

/** What this browser tells the user about new events: a card in the page and, if wanted, a notification. */
export function useAlerts(onOpen: (toast: Toast) => void) {
  // Compare the full record, including its revision. Permission can change independently.
  const [state, setState] = useState(() => viewerState(readAlertValue() ?? null))
  const latest = useRef(state)
  const [toasts, setToasts] = useState<Toast[]>([])
  const [notifications] = useState(createNotifications)

  const apply = useCallback((next: typeof state) => {
    latest.current = next
    notifications.clear()
    setState(next)
    if (next.settings.choice === 'off') setToasts([])
  }, [notifications])

  // Storage events can arrive late or out of order. Never echo another tab's write.
  const sync = useCallback(() => {
    const value = readAlertValue()
    if (value !== undefined && value !== latest.current.value) {
      apply(viewerState(value, latest.current.failed))
    }
    return value
  }, [apply])

  useLayoutEffect(() => {
    const onStorage = (event: StorageEvent) => {
      if (event.key !== ALERTS_KEY && event.key !== null) return
      const before = latest.current
      sync()
      // Older tabs can write identical records without revisions. Use the transition only to
      // retire callbacks if it started from the exact record this viewer is still using.
      const leftPreviousValue = event.oldValue === before.value && event.newValue !== before.value
      if (latest.current === before && (event.key === null || leftPreviousValue)) {
        apply({ ...before, settings: { ...before.settings } })
      }
    }
    window.addEventListener('storage', onStorage)
    sync()
    return () => {
      window.removeEventListener('storage', onStorage)
      notifications.clear()
    }
  }, [apply, notifications, sync])

  const change = (edit: AlertChange) => {
    const value = sync()
    const current = latest.current
    // Only enabling waits for permission. Apply direct choices to the newest saved preferences.
    const enabling = edit.system === true
    if (enabling && current !== state) return
    const preferences = { ...current.preferences, ...edit }
    const saved = value === undefined ? undefined : saveAlerts(preferences)
    apply(viewerState(saved ?? current.value, current.failed && !enabling, preferences))
  }

  const close = useCallback((key: string) => setToasts(all => all.filter(toast => toast.key !== key)), [])

  /** `watching` is true while this camera fills the page, so the user sees it happen. */
  const announce = (toast: Toast, watching: boolean) => {
    const { event, cameraName, key, signal } = toast
    if (signal.aborted) return
    sync()
    const current = latest.current
    if (!isWanted(event, current.settings.choice) || (!document.hidden && watching)) return
    if (document.hidden && current.settings.system) {
      const shown = notifications.notify(
        alertText(event, cameraName), formatTime(event.timestamp), key, signal, () => {
          sync()
          if (latest.current === current) {
            window.focus()
            onOpen(toast)
          }
        },
      )
      if (!shown) {
        // A browser failure belongs to this viewer. Never write from the event stream.
        sync()
        const { value, preferences } = latest.current
        apply(viewerState(value, true, preferences))
        if (!isWanted(event, latest.current.settings.choice)) return
      }
    }
    setToasts(all => [toast, ...all.filter(({ key }) => key !== toast.key)].slice(0, MOST_TOASTS))
  }

  return { settings: state.settings, change, toasts, announce, close }
}

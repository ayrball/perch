import { useCallback, useState } from 'react'
import type { Toast } from '../components/Toasts'
import { alertText, isWanted, loadAlerts, notify, saveAlerts, type AlertSettings } from '../lib/alerts'
import { formatTime } from '../lib/format'

const MOST_TOASTS = 3

/** What this browser tells the user about new events: a card in the page and, if wanted, a notification. */
export function useAlerts(onOpen: (toast: Toast) => void) {
  const [settings, setSettings] = useState(loadAlerts)
  const [toasts, setToasts] = useState<Toast[]>([])

  const change = (next: AlertSettings) => {
    saveAlerts(next)
    setSettings(next)
    if (next.choice === 'off') setToasts([])
  }

  const close = useCallback((key: string) => setToasts(all => all.filter(toast => toast.key !== key)), [])

  /** `watching` is true while this camera fills the page, so the user sees it happen. */
  const announce = (toast: Toast, watching: boolean) => {
    if (!isWanted(toast.event, settings.choice)) return
    if (document.hidden) {
      const { event, cameraName, key } = toast
      const shown = settings.system && notify(alertText(event, cameraName), formatTime(event.timestamp), key, () => onOpen(toast))
      if (settings.system && !shown) change({ ...settings, system: false })
    } else if (watching) {
      return
    }
    setToasts(all => [toast, ...all.filter(({ key }) => key !== toast.key)].slice(0, MOST_TOASTS))
  }

  return { settings, change, toasts, announce, close }
}

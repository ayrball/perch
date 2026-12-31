import { useEffect, useState } from 'react'
import { useSnapshot } from '../hooks/useMedia'
import type { PerchClient, PerchEvent } from '../lib/api'
import { eventKind, eventLabel } from '../lib/day'
import { formatTime } from '../lib/format'
import { Icon } from './Icon'
import { IconButton } from './IconButton'

export const TOAST_MS = 8000

export interface Toast {
  key: string
  cameraId: string
  cameraName: string
  signal: AbortSignal
  event: PerchEvent
}

interface ToastsProps {
  toasts: Toast[]
  clientFor: (cameraId: string) => PerchClient | null
  onOpen: (toast: Toast) => void
  onClose: (key: string) => void
}

export function Toasts({ toasts, clientFor, onOpen, onClose }: ToastsProps) {
  return (
    <div role="status" aria-label="Alerts" className="toasts">
      {toasts.map(toast => (
        <ToastRow key={toast.key} toast={toast} client={clientFor(toast.cameraId)} onOpen={onOpen} onClose={onClose} />
      ))}
    </div>
  )
}

interface ToastRowProps extends Omit<ToastsProps, 'toasts' | 'clientFor'> {
  toast: Toast
  client: PerchClient | null
}

function ToastRow({ toast, client, onOpen, onClose }: ToastRowProps) {
  const { key, cameraId, cameraName, event } = toast
  const photo = useSnapshot(client, cameraId, event.hasSnapshot ? event.id : null)
  // It waits while the mouse or the keyboard is on it.
  const [held, setHeld] = useState(false)

  useEffect(() => {
    if (held) return
    const timer = setTimeout(() => onClose(key), TOAST_MS)
    return () => clearTimeout(timer)
  }, [held, key, onClose])

  return (
    <div
      className="toast"
      data-testid="toast"
      onPointerEnter={() => setHeld(true)}
      onPointerLeave={() => setHeld(false)}
      onFocus={() => setHeld(true)}
      onBlur={() => setHeld(false)}
    >
      <button className="toast-open" onClick={() => onOpen(toast)}>
        <span className="photo">{photo ? <img src={photo} alt="" /> : <Icon name={eventKind(event)} />}</span>
        <span className="event-text">
          <span className="event-label">{eventLabel(event)}</span>
          <span className="muted">
            {cameraName}, {formatTime(event.timestamp)}
          </span>
        </span>
      </button>
      <IconButton icon="close" label="Dismiss" className="plain" onClick={() => onClose(key)} />
    </div>
  )
}

import { useState, type Ref } from 'react'
import type { LinkedCamera } from '../hooks/useCameraLinks'
import { useDialog } from '../hooks/useDialog'
import { describeError, type PerchClient, type Status } from '../lib/api'

const SIREN_SECONDS = 10

interface CameraActionsProps {
  link: LinkedCamera
  onBack: () => void
  backRef: Ref<HTMLButtonElement>
}

export function CameraActions({ link, onBack, backRef }: CameraActionsProps) {
  const { client, status, applyStatus, camera } = link
  const [busy, setBusy] = useState(false)
  const [confirming, setConfirming] = useState(false)
  const [message, setMessage] = useState<{ text: string; failed: boolean } | null>(null)

  const run = async (command: (client: PerchClient) => Promise<Status>, done?: string) => {
    if (!client || busy) return
    setBusy(true)
    setMessage(null)
    try {
      applyStatus(await command(client))
      if (done) setMessage({ text: done, failed: false })
    } catch (error) {
      setMessage({ text: describeError(error), failed: true })
    } finally {
      setBusy(false)
    }
  }

  const sirenOn = status?.sirenActive ?? false
  const lightOn = status?.flashlight ?? false

  return (
    <div className="actions">
      {/* aria-disabled instead of disabled: a disabled button would lose the keyboard focus. */}
      <div className="actions-row" role="group" aria-label={`Controls for ${camera.name}`}>
        <button ref={backRef} className="button" onClick={onBack}>
          Back
        </button>
        <button
          className="button"
          aria-pressed={lightOn}
          aria-disabled={busy || !client}
          onClick={() => void run(api => api.setFlashlight(!lightOn))}
        >
          {lightOn ? 'Flashlight on' : 'Flashlight'}
        </button>
        <button
          className="button"
          aria-disabled={busy || !client}
          onClick={() => {
            if (sirenOn) void run(api => api.stopSiren())
            else if (client) setConfirming(true)
          }}
        >
          {sirenOn ? 'Stop siren' : 'Siren'}
        </button>
        <button
          className="button"
          aria-disabled={busy || !client}
          onClick={() => void run(api => api.flipCamera(), 'The camera flips when the current clip ends.')}
        >
          Flip camera
        </button>
      </div>
      {message && <p role={message.failed ? 'alert' : 'status'}>{message.text}</p>}
      {confirming && (
        <SirenDialog
          name={camera.name}
          onCancel={() => setConfirming(false)}
          onConfirm={() => {
            setConfirming(false)
            void run(api => api.startSiren(SIREN_SECONDS))
          }}
        />
      )}
    </div>
  )
}

function SirenDialog({ name, onCancel, onConfirm }: { name: string; onCancel: () => void; onConfirm: () => void }) {
  const dialog = useDialog<HTMLDivElement>(onCancel)
  return (
    <div className="scrim">
      <div {...dialog} role="alertdialog" aria-modal="true" aria-labelledby="siren-title" aria-describedby="siren-text" className="confirm">
        <h2 id="siren-title">Sound the siren?</h2>
        <p id="siren-text">
          {name} plays a loud alarm for {SIREN_SECONDS} seconds.
        </p>
        <div className="button-row">
          <button className="button" onClick={onCancel}>
            Cancel
          </button>
          <button className="button primary" onClick={onConfirm}>
            Sound siren
          </button>
        </div>
      </div>
    </div>
  )
}

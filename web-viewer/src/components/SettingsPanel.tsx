import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import type { LinkedCamera } from '../hooks/useCameraLinks'
import { canNotify, type AlertChange, type AlertSettings } from '../lib/alerts'
import { isGuestCode, type PerchClient } from '../lib/api'
import type { Camera } from '../lib/cameras'
import { SignOut } from './AccountGate'
import { CameraSettings } from './CameraSettings'
import { Icon } from './Icon'
import { IconButton } from './IconButton'
import { PairForm } from './PairForm'
import { DialogKeys, Recordings } from './Recordings'
import { Choice, Switch } from './fields'

interface SettingsPanelProps {
  links: LinkedCamera[]
  initialId: string
  alerts: AlertSettings
  onAlerts: (change: AlertChange) => void
  onAdd: (camera: Camera) => void
  onRemove: (cameraId: string) => void
  onRename: (cameraId: string, name: string) => void
  onClose: () => void
}

export function SettingsPanel({ links, initialId, alerts, onAlerts, onAdd, onRemove, onRename, onClose }: SettingsPanelProps) {
  const [chosenId, setChosenId] = useState(initialId)
  const [adding, setAdding] = useState(false)
  const chosen = links.find(({ camera }) => camera.id === chosenId) ?? links[0]
  const [library, setLibrary] = useState<{ id: string; client: PerchClient } | null>(null)
  const opener = useRef<HTMLButtonElement>(null)
  const settings = useRef<HTMLDivElement>(null)
  const [originalFocus] = useState(() => document.activeElement)
  const ownerClient = chosen?.connection === 'online' && chosen.status && chosen.status.access === undefined &&
    !isGuestCode(chosen.camera.token) ? chosen.client : null
  const showing = !!library && library.id === chosen?.camera.id && library.client === ownerClient
  const back = () => setLibrary(null)
  useEffect(() => {
    settings.current?.focus()
    return () => {
      if (originalFocus instanceof HTMLElement && originalFocus.isConnected) originalFocus.focus()
    }
  }, [originalFocus])
  const wasShowing = useRef(false)
  useLayoutEffect(() => {
    if (library && !showing) setLibrary(null)
    if (wasShowing.current && !showing) (opener.current ?? settings.current)?.focus()
    wasShowing.current = showing
  }, [library, showing])

  if (!chosen) return null
  return (
    <div className="scrim">
      <div
        ref={settings}
        hidden={showing}
        inert={showing}
        tabIndex={-1}
        role={showing ? undefined : 'dialog'}
        aria-modal={showing ? undefined : true}
        aria-labelledby="settings-title"
        className="settings"
      >
        {!showing && <DialogKeys panel={settings} onEscape={onClose} />}
        <header className="settings-header">
          <h1 id="settings-title">Settings</h1>
          <IconButton icon="close" label="Close" className="plain" onClick={onClose} />
        </header>

        <SignOut />
        <section aria-labelledby="alerts-title">
          <h2 id="alerts-title">Alerts in this browser</h2>
          <div className="rows">
            <Choice
              label="While this page is open"
              value={alerts.choice}
              options={[
                ['people', 'People only'],
                ['all', 'All'],
                ['off', 'Off'],
              ]}
              onChange={choice => onAlerts({ choice })}
            />
            {canNotify() && alerts.choice !== 'off' && <SystemAlerts alerts={alerts} onAlerts={onAlerts} />}
          </div>
        </section>

        <section aria-labelledby="cameras-title">
          <h2 id="cameras-title">Cameras</h2>
          <div role="group" aria-label="Choose a camera" className="chips">
            {links.map(({ camera, connection }) => (
              <button key={camera.id} aria-pressed={camera.id === chosen.camera.id} onClick={() => setChosenId(camera.id)}>
                {camera.name}
                {connection !== 'online' && connection !== 'connecting' && <span className="muted">Not reachable</span>}
              </button>
            ))}
            <button aria-expanded={adding} onClick={() => setAdding(!adding)}>
              <Icon name="plus" size={18} />
              Add another camera
            </button>
          </div>
          {ownerClient && (
            <div className="button-row">
              <button
                ref={opener}
                className="button"
                onClick={() => setLibrary({ id: chosen.camera.id, client: ownerClient })}
              >
                Recordings
              </button>
            </div>
          )}
          {adding && (
            <PairForm
              onAdd={camera => {
                onAdd(camera)
                setChosenId(camera.id)
                setAdding(false)
              }}
            />
          )}
        </section>

        <CameraSettings
          key={chosen.camera.id}
          link={chosen}
          onRename={name => onRename(chosen.camera.id, name)}
          onRemove={() => onRemove(chosen.camera.id)}
        />
      </div>
      {showing && <Recordings camera={chosen.camera} client={library.client} onBack={back} onClose={onClose} />}
    </div>
  )
}

function SystemAlerts({ alerts, onAlerts }: Pick<SettingsPanelProps, 'alerts' | 'onAlerts'>) {
  const [refused, setRefused] = useState(false)
  const request = useRef(0)
  // A permission prompt can outlive this panel, its settings or a newer request.
  useLayoutEffect(() => () => { request.current++ }, [alerts])

  const turn = async (on: boolean) => {
    const id = ++request.current
    let allowed = false
    try {
      allowed = !on || (await Notification.requestPermission()) === 'granted'
    } catch {
      // Keep in-page alerts when the browser rejects the request.
    }
    if (request.current !== id) return
    setRefused(!allowed)
    if (allowed) onAlerts({ system: on })
  }
  return (
    <Switch
      label="Also when the page is in the background"
      hint={refused ? 'Notifications are blocked for this page. Allow them in your browser first.' : undefined}
      value={alerts.system}
      onChange={on => void turn(on)}
    />
  )
}

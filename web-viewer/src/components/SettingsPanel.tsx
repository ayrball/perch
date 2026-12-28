import { useState } from 'react'
import type { LinkedCamera } from '../hooks/useCameraLinks'
import { useDialog } from '../hooks/useDialog'
import { canNotify, type AlertSettings } from '../lib/alerts'
import type { Camera } from '../lib/cameras'
import { SignOut } from './AccountGate'
import { CameraSettings } from './CameraSettings'
import { Icon } from './Icon'
import { IconButton } from './IconButton'
import { PairForm } from './PairForm'
import { Choice, Switch } from './fields'

interface SettingsPanelProps {
  links: LinkedCamera[]
  initialId: string
  alerts: AlertSettings
  onAlerts: (alerts: AlertSettings) => void
  onAdd: (camera: Camera) => void
  onRemove: (cameraId: string) => void
  onRename: (cameraId: string, name: string) => void
  onClose: () => void
}

export function SettingsPanel({ links, initialId, alerts, onAlerts, onAdd, onRemove, onRename, onClose }: SettingsPanelProps) {
  const dialog = useDialog<HTMLDivElement>(onClose)
  const [chosenId, setChosenId] = useState(initialId)
  const [adding, setAdding] = useState(false)
  const chosen = links.find(({ camera }) => camera.id === chosenId) ?? links[0]

  return (
    <div className="scrim">
      <div {...dialog} role="dialog" aria-modal="true" aria-labelledby="settings-title" className="settings">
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
              onChange={choice => onAlerts({ ...alerts, choice })}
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
    </div>
  )
}

function SystemAlerts({ alerts, onAlerts }: Pick<SettingsPanelProps, 'alerts' | 'onAlerts'>) {
  const [refused, setRefused] = useState(false)
  const turn = async (on: boolean) => {
    const allowed = !on || (await Notification.requestPermission()) === 'granted'
    setRefused(!allowed)
    if (allowed) onAlerts({ ...alerts, system: on })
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

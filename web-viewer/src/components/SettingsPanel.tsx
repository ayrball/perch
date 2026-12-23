import { useCallback, useEffect, useId, useRef, useState, type ReactNode } from 'react'
import type { LinkedCamera } from '../hooks/useCameraLinks'
import { useDialog } from '../hooks/useDialog'
import { describeError, VIDEO_QUALITIES, type CameraSettings, type PerchClient, type SettingsChange, type Status } from '../lib/api'
import type { Camera } from '../lib/cameras'
import { formatBytes } from '../lib/format'
import { PairForm } from './PairForm'

interface SettingsPanelProps {
  links: LinkedCamera[]
  initialId: string
  onAdd: (camera: Camera) => void
  onRemove: (cameraId: string) => void
  onRename: (cameraId: string, name: string) => void
  onClose: () => void
}

export function SettingsPanel({ links, initialId, onAdd, onRemove, onRename, onClose }: SettingsPanelProps) {
  const dialog = useDialog<HTMLDivElement>(onClose)
  const [chosenId, setChosenId] = useState(initialId)
  const [adding, setAdding] = useState(false)
  const [removing, setRemoving] = useState<string | null>(null)
  const chosen = links.find(({ camera }) => camera.id === chosenId) ?? links[0]

  return (
    <div className="scrim">
      <div {...dialog} role="dialog" aria-modal="true" aria-labelledby="settings-title" className="settings">
        <header className="settings-header">
          <h1 id="settings-title">Settings</h1>
          <button className="button" onClick={onClose}>
            Close
          </button>
        </header>

        <section aria-labelledby="cameras-title">
          <h2 id="cameras-title">Cameras</h2>
          <ul className="camera-list">
            {links.map(({ camera, connection }) => (
              <li key={camera.id}>
                <button
                  className="camera-choice"
                  aria-pressed={camera.id === chosen.camera.id}
                  onClick={() => setChosenId(camera.id)}
                >
                  <span>{camera.name}</span>
                  {connection !== 'online' && (
                    <span className="muted">{connection === 'connecting' ? 'Connecting' : 'Not reachable'}</span>
                  )}
                </button>
                <button
                  className="button"
                  aria-label={`Remove ${camera.name}`}
                  onClick={() => setRemoving(camera.id)}
                >
                  Remove
                </button>
                {removing === camera.id && (
                  <div className="confirm-line" role="group" aria-label={`Remove ${camera.name}?`}>
                    <p>To add {camera.name} again you need its code.</p>
                    <div className="button-row">
                      <button className="button" onClick={() => setRemoving(null)}>
                        Keep
                      </button>
                      <button
                        className="button primary"
                        onClick={() => {
                          setRemoving(null)
                          onRemove(camera.id)
                        }}
                      >
                        Remove camera
                      </button>
                    </div>
                  </div>
                )}
              </li>
            ))}
          </ul>
          {adding ? (
            <PairForm
              onAdd={camera => {
                onAdd(camera)
                setChosenId(camera.id)
                setAdding(false)
              }}
            />
          ) : (
            <button className="button" onClick={() => setAdding(true)}>
              Add another camera
            </button>
          )}
        </section>

        <CameraSection key={chosen.camera.id} link={chosen} onRename={name => onRename(chosen.camera.id, name)} />
      </div>
    </div>
  )
}

function healthLine({ battery, storage, throttled }: Status): string {
  const parts: string[] = []
  if (battery?.percent != null) parts.push(`Battery ${Math.round(battery.percent)}%${battery.charging ? ', charging' : ''}.`)
  if (battery?.temperatureC != null) parts.push(`${Math.round(battery.temperatureC)} °C.`)
  if (storage) parts.push(`Clips use ${formatBytes(storage.usedBytes)} of ${formatBytes(storage.limitBytes)}.`)
  if (throttled) parts.push('The phone is hot and records at lower quality.')
  return parts.join(' ')
}

/**
 * The camera's settings. A change shows at once and is sent in order; when the camera refuses it,
 * the real value comes back.
 */
function useSettings(client: PerchClient | null) {
  const [saved, setSaved] = useState<CameraSettings | null>(null)
  const [pending, setPending] = useState<SettingsChange>({})
  const [error, setError] = useState<string | null>(null)
  const queue = useRef<Promise<void>>(Promise.resolve())
  const waiting = useRef(0)
  const clientRef = useRef(client)
  clientRef.current = client
  const online = client !== null

  const load = useCallback(async () => {
    try {
      const settings = await clientRef.current?.getSettings()
      if (settings) setSaved(settings)
      return true
    } catch (reason) {
      setError(describeError(reason))
      return false
    }
  }, [])

  useEffect(() => {
    if (online) void load().then(ok => ok && setError(null))
  }, [online, load])

  const save = (change: SettingsChange, onSaved?: (settings: CameraSettings) => void) => {
    waiting.current++
    setPending(current => ({ ...current, ...change }))
    setError(null)
    queue.current = queue.current.then(async () => {
      try {
        if (!clientRef.current) throw new Error()
        const settings = await clientRef.current.changeSettings(change)
        setSaved(settings)
        onSaved?.(settings)
      } catch (reason) {
        // The camera may have taken the change although the answer got lost, so ask for the real values.
        await load()
        setError(`Not saved. ${reason instanceof Error && reason.message ? describeError(reason) : "The camera can't be reached."}`)
      }
      if (--waiting.current === 0) setPending({})
    })
  }

  return { settings: saved && { ...saved, ...pending }, error, save, retry: () => void load().then(ok => ok && setError(null)) }
}

function CameraSection({ link, onRename }: { link: LinkedCamera; onRename: (name: string) => void }) {
  const { camera, client, status } = link
  const { settings, error, save, retry } = useSettings(client)

  return (
    <section aria-labelledby="camera-title">
      <h2 id="camera-title">{camera.name}</h2>
      {status && <p className="muted">{healthLine(status)}</p>}
      {!client && link.connection !== 'connecting' && (
        <p role="status" className="notice">
          {link.connection === 'unauthorized'
            ? 'This camera has a new code. Add it again with the new code.'
            : "This camera can't be reached. Its settings can be changed when it is back."}
        </p>
      )}
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {!settings && client && error && (
        <button className="button" onClick={retry}>
          Try again
        </button>
      )}
      {settings && (
        <fieldset disabled={!client} className="fields">
          <legend className="visually-hidden">Settings of {camera.name}</legend>
          <NameField value={settings.cameraName} onSave={cameraName => save({ cameraName }, saved => onRename(saved.cameraName))} />
          <Choice
            label="Save"
            value={settings.recordMode}
            options={[
              ['MOTION', 'Motion clips only'],
              ['CONTINUOUS', 'Everything'],
            ]}
            onChange={recordMode => save({ recordMode })}
          />
          <Choice
            label="Motion sensitivity"
            value={nearest(settings.motionSensitivity, SENSITIVITIES)}
            options={[
              [0.4, 'Low'],
              [0.7, 'Medium'],
              [0.9, 'High'],
            ]}
            onChange={motionSensitivity => save({ motionSensitivity })}
          />
          <Choice
            label="Quality"
            value={settings.videoQuality}
            options={VIDEO_QUALITIES.map(quality => [quality, quality])}
            onChange={videoQuality => save({ videoQuality })}
          />
          <Choice
            label="Delete Drive clips after"
            value={settings.driveKeepDays}
            options={withCurrent(KEEP_DAYS, settings.driveKeepDays).map(days => [days, days === 0 ? 'Never' : `${days} days`])}
            onChange={driveKeepDays => save({ driveKeepDays })}
          />
          <Choice
            label="Drive space limit"
            value={settings.driveMaxGb}
            options={withCurrent(MAX_GB, settings.driveMaxGb).map(gb => [gb, gb === 0 ? 'No limit' : `${gb} GB`])}
            onChange={driveMaxGb => save({ driveMaxGb })}
          />
          <Choice
            label="Alerts"
            value={settings.alertsPeopleOnly ? 'people' : 'all'}
            options={[
              ['people', 'People only'],
              ['all', 'People and motion'],
            ]}
            onChange={value => save({ alertsPeopleOnly: value === 'people' })}
          />
          <ReadOnly label="Sound" value={settings.recordAudio ? 'On' : 'Off'} />
          <ReadOnly
            label="Google Drive"
            value={!settings.driveConnected ? 'Not connected' : status?.backup?.state === 'needs_auth' ? 'Needs a new sign-in' : 'Connected'}
          />
        </fieldset>
      )}
    </section>
  )
}

const SENSITIVITIES = [0.4, 0.7, 0.9]
const KEEP_DAYS = [7, 14, 30, 0]
const MAX_GB = [5, 10, 25, 50, 0]

export function nearest(value: number, choices: number[]): number {
  return choices.reduce((best, choice) => (Math.abs(choice - value) < Math.abs(best - value) ? choice : best))
}

/** A value set some other way stays visible instead of showing as something it is not. */
function withCurrent(choices: number[], current: number): number[] {
  return choices.includes(current) ? choices : [current, ...choices]
}

function Row({ label, htmlFor, children }: { label: string; htmlFor?: string; children: ReactNode }) {
  return (
    <div className="row">
      {htmlFor ? <label htmlFor={htmlFor}>{label}</label> : <span>{label}</span>}
      {children}
    </div>
  )
}

interface ChoiceProps<T extends string | number> {
  label: string
  value: T
  options: [value: T, label: string][]
  onChange: (value: T) => void
}

function Choice<T extends string | number>({ label, value, options, onChange }: ChoiceProps<T>) {
  const id = useId()
  return (
    <Row label={label} htmlFor={id}>
      <select id={id} value={value} onChange={event => onChange(options[event.target.selectedIndex][0])}>
        {options.map(([option, text]) => (
          <option key={option} value={option}>
            {text}
          </option>
        ))}
      </select>
    </Row>
  )
}

function ReadOnly({ label, value }: { label: string; value: string }) {
  return (
    <Row label={label}>
      <span className="read-only">
        {value}
        <span className="muted">Change this on the camera phone</span>
      </span>
    </Row>
  )
}

/** Saved when you leave the field or press Enter. */
function NameField({ value, onSave }: { value: string; onSave: (name: string) => void }) {
  const id = useId()
  const [draft, setDraft] = useState<string | null>(null)

  const commit = () => {
    const name = draft?.trim()
    if (name && name !== value) onSave(name)
    setDraft(null)
  }

  return (
    <Row label="Name" htmlFor={id}>
      <input
        id={id}
        type="text"
        maxLength={40}
        autoComplete="off"
        value={draft ?? value}
        onChange={event => setDraft(event.target.value)}
        onBlur={commit}
        onKeyDown={event => {
          if (event.key === 'Enter') commit()
        }}
      />
    </Row>
  )
}

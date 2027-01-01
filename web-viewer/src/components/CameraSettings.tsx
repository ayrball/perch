import { useState } from 'react'
import { accessOf, type LinkedCamera } from '../hooks/useCameraLinks'
import { useMessages } from '../hooks/useMessages'
import { useSettings } from '../hooks/useSettings'
import { VIDEO_QUALITIES, type CameraSettings as Settings, type PerchClient, type SettingsChange, type Status } from '../lib/api'
import { formatBytes } from '../lib/format'
import { NETWORK_PAUSED } from '../lib/cameraLink'
import { describeSpace } from '../lib/recording'
import { Choice, Group, NameField, ReadOnly, Slider, Switch } from './fields'

const SENSITIVITIES = [0.4, 0.7, 0.9]
const KEEP_DAYS = [7, 14, 30, 0]
const MAX_GB = [5, 10, 25, 50, 0]
const PHONE_GB = [2, 4, 8, 16, 32, 64]
const DELAYS = [5, 10, 15, 30, 60, 120]
const NEEDS_MIC = 'Allow the microphone in the Perch app on the camera phone first.'

export function nearest(value: number, choices: number[]): number {
  return choices.reduce((best, choice) => (Math.abs(choice - value) < Math.abs(best - value) ? choice : best))
}

/** A value set some other way stays visible instead of showing as something it is not. */
function withCurrent(choices: number[], current: number): number[] {
  return choices.includes(current) ? choices : [current, ...choices]
}

const delayText = (seconds: number) =>
  seconds >= 60 && seconds % 60 === 0 ? `${seconds / 60} ${seconds === 60 ? 'minute' : 'minutes'}` : `${seconds} seconds`

function healthLine({ battery, storage, throttled }: Status): string {
  const parts: string[] = []
  if (battery?.percent != null) parts.push(`Battery ${Math.round(battery.percent)}%${battery.charging ? ', charging' : ''}.`)
  if (battery?.temperatureC != null) parts.push(`${Math.round(battery.temperatureC)} °C.`)
  if (storage) parts.push(`Clips use ${formatBytes(storage.usedBytes)} of ${formatBytes(storage.limitBytes)}.`)
  if (throttled) parts.push('The phone is hot and records at lower quality.')
  return parts.join(' ')
}

interface CameraSettingsProps {
  link: LinkedCamera
  onRename: (name: string) => void
  onRemove: () => void
}

export function CameraSettings({ link, onRename, onRemove }: CameraSettingsProps) {
  const { camera, client, status } = link
  const access = accessOf(link)
  const { settings, error, save, retry } = useSettings(access ? null : client)
  if (access) return (
    <div className="camera-settings">
      {link.connection === 'paused' && <p role="status" className="notice">{NETWORK_PAUSED}</p>}
      <p>{!status ? 'Family camera' : access === 'live' ? 'Live view only' : 'Live view and recorded events'}</p>
      <RemoveCamera name={camera.name} onRemove={onRemove} />
    </div>
  )

  return (
    <div className="camera-settings" role="group" aria-labelledby="camera-title">
      <h2 id="camera-title">{camera.name}</h2>
      {status && <p className="muted">{healthLine(status)}</p>}
      {!client && link.connection !== 'connecting' && (
        <p role="status" className="notice">
          {link.connection === 'paused' ? NETWORK_PAUSED : link.connection === 'unauthorized'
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
          <div className="rows">
            <NameField value={settings.cameraName} onSave={cameraName => save({ cameraName }, saved => onRename(saved.cameraName))} />
          </div>
          <Fields settings={settings} status={status} client={client} save={save} />
        </fieldset>
      )}
      <RemoveCamera name={camera.name} onRemove={onRemove} />
    </div>
  )
}

interface FieldsProps {
  settings: Settings
  status: Status | null
  client: PerchClient | null
  save: (change: SettingsChange) => void
}

function Fields({ settings, status, client, save }: FieldsProps) {
  const qualities = VIDEO_QUALITIES.filter(
    quality => quality === settings.videoQuality || !status?.supportedQualities.length || status.supportedQualities.includes(quality),
  )
  const toDrive = settings.driveConnected && settings.driveMaxGb > 0
  const space = describeSpace(settings.videoQuality, toDrive ? settings.driveMaxGb : settings.maxStorageGb)
  const lower =
    status && VIDEO_QUALITIES.indexOf(status.videoQuality) < VIDEO_QUALITIES.indexOf(settings.videoQuality)
      ? ` The phone records ${status.videoQuality} now, because it can't do more at the moment.`
      : ''

  return (
    <>
      <Group title="Recording">
        <Choice
          label="Save"
          value={settings.recordMode}
          options={[
            ['MOTION', 'Only motion'],
            ['CONTINUOUS', 'Everything'],
          ]}
          onChange={recordMode => save({ recordMode })}
        />
        <Choice
          label="Quality"
          hint={`${space}${lower}`}
          value={settings.videoQuality}
          options={qualities.map(quality => [quality, quality] as const)}
          onChange={videoQuality => save({ videoQuality })}
        />
      </Group>

      <Group title="Detection">
        <Switch label="Motion" value={settings.motionDetection} onChange={motionDetection => save({ motionDetection })} />
        <Choice
          label="Motion sensitivity"
          value={nearest(settings.motionSensitivity, SENSITIVITIES)}
          disabled={!settings.motionDetection}
          options={[
            [0.4, 'Low'],
            [0.7, 'Medium'],
            [0.9, 'High'],
          ]}
          onChange={motionSensitivity => save({ motionSensitivity })}
        />
        <Switch
          label="People, pets and vehicles"
          hint="The phone looks for them by itself. No picture leaves it for this."
          value={settings.objectDetection}
          onChange={objectDetection => save({ objectDetection })}
        />
      </Group>

      <Group title="Night">
        <Choice
          label="Night mode"
          value={settings.nightMode}
          options={[
            ['AUTO', 'Auto'],
            ['ON', 'On'],
            ['OFF', 'Off'],
          ]}
          onChange={nightMode => save({ nightMode })}
        />
        <Switch
          label="Light on for a person"
          hint="Turns the phone's light on when a person comes into view in the dark."
          value={settings.nightLight}
          onChange={nightLight => save({ nightLight })}
        />
      </Group>

      <Greeting settings={settings} client={client} save={save} />

      <Group title="Sound">
        <Switch
          label="Record sound"
          hint={
            settings.micAllowed
              ? 'Many places only allow this when everybody who is recorded knows it. Check the law where you live.'
              : NEEDS_MIC
          }
          value={settings.recordAudio}
          disabled={!settings.micAllowed}
          onChange={recordAudio => save({ recordAudio })}
        />
        <Switch
          label="Viewers can listen"
          hint={settings.micAllowed ? undefined : NEEDS_MIC}
          value={settings.viewersCanHear}
          disabled={!settings.micAllowed}
          onChange={viewersCanHear => save({ viewersCanHear })}
        />
        <Slider
          label="Speaker volume"
          hint="For greetings, messages and talking."
          value={settings.speakerVolume}
          min={10}
          max={100}
          step={5}
          unit="%"
          onChange={speakerVolume => save({ speakerVolume })}
        />
      </Group>

      <Group title="Google Drive">
        <ReadOnly
          label="Account"
          hint="Change this on the camera phone."
          value={!settings.driveConnected ? 'Not connected' : status?.backup?.state === 'needs_auth' ? 'Needs a new sign-in' : 'Connected'}
        />
        <Choice
          label="Delete Drive clips after"
          value={settings.driveKeepDays}
          options={withCurrent(KEEP_DAYS, settings.driveKeepDays).map(days => [days, days === 0 ? 'Never' : `${days} days`] as const)}
          onChange={driveKeepDays => save({ driveKeepDays })}
        />
        <Choice
          label="Drive space limit"
          value={settings.driveMaxGb}
          options={withCurrent(MAX_GB, settings.driveMaxGb).map(gb => [gb, gb === 0 ? 'No limit' : `${gb} GB`] as const)}
          onChange={driveMaxGb => save({ driveMaxGb })}
        />
      </Group>

      <Group title="Storage">
        <Choice
          label="Space for clips"
          hint="The oldest clips make room for new ones."
          value={settings.maxStorageGb}
          options={withCurrent(PHONE_GB, settings.maxStorageGb).map(gb => [gb, `${gb} GB`] as const)}
          onChange={maxStorageGb => save({ maxStorageGb })}
        />
      </Group>

      <Group title="Alerts on the camera phone">
        <Switch
          label="Notifications"
          value={settings.cameraNotifications}
          onChange={cameraNotifications => save({ cameraNotifications })}
        />
        <Choice
          label="Alert about"
          value={settings.alertsPeopleOnly ? 'people' : 'all'}
          disabled={!settings.cameraNotifications}
          options={[
            ['people', 'People only'],
            ['all', 'People and motion'],
          ]}
          onChange={value => save({ alertsPeopleOnly: value === 'people' })}
        />
      </Group>
    </>
  )
}

function Greeting({ settings, client, save }: Omit<FieldsProps, 'status'>) {
  const { messages } = useMessages(client)
  const choices = (messages ?? []).map(({ id, name }) => [id, name] as const)
  const known = choices.some(([id]) => id === settings.greetingMessageId)
  return (
    <Group title="Greeting" note="The phone speaks to a person who stays in view.">
      <Switch label="Greet visitors" value={settings.greeting} onChange={greeting => save({ greeting })} />
      <Choice
        label="Wait before speaking"
        value={settings.greetingDelaySeconds}
        disabled={!settings.greeting}
        options={withCurrent(DELAYS, settings.greetingDelaySeconds).map(seconds => [seconds, delayText(seconds)] as const)}
        onChange={greetingDelaySeconds => save({ greetingDelaySeconds })}
      />
      <Choice
        label="Message"
        hint="Add your own under Messages in the live view."
        value={settings.greetingMessageId}
        disabled={!settings.greeting || !messages}
        options={known ? choices : [[settings.greetingMessageId, messages ? 'Choose a message' : 'Loading'], ...choices]}
        onChange={greetingMessageId => save({ greetingMessageId })}
      />
      <Switch
        label="Let visitors leave a message"
        hint={settings.micAllowed ? 'After the greeting, the phone records what they say.' : NEEDS_MIC}
        value={settings.takeMessages}
        disabled={!settings.micAllowed || !settings.greeting}
        onChange={takeMessages => save({ takeMessages })}
      />
    </Group>
  )
}

function RemoveCamera({ name, onRemove }: { name: string; onRemove: () => void }) {
  const [asking, setAsking] = useState(false)
  return (
    <Group title="Remove camera">
      {asking ? (
        <div className="confirm-line" role="group" aria-label={`Remove ${name}?`}>
          <p>Only this browser forgets {name}. To add it again you need its code.</p>
          <div className="button-row">
            <button className="button" autoFocus onClick={() => setAsking(false)}>
              Keep
            </button>
            <button className="button danger" onClick={onRemove}>
              Remove camera
            </button>
          </div>
        </div>
      ) : (
        <button className="button danger-text" onClick={() => setAsking(true)}>
          Remove {name}
        </button>
      )}
    </Group>
  )
}

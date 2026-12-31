import { useEffect, useRef, useState, type Ref, type RefObject } from 'react'
import { useAdjust } from '../hooks/useAdjust'
import { accessOf, type LinkedCamera } from '../hooks/useCameraLinks'
import { useCommands } from '../hooks/useCommands'
import { useIdle } from '../hooks/useIdle'
import { usePressToTalk } from '../hooks/usePressToTalk'
import { useSettings } from '../hooks/useSettings'
import { canTalk, useSound, type Talk } from '../hooks/useSound'
import type { CameraSettings, NightMode } from '../lib/api'
import { loadBoxes, saveBoxes } from '../lib/cameras'
import type { Rect } from '../lib/videoRect'
import { DisplayControls } from './DisplayControls'
import { ConfirmDialog } from './ConfirmDialog'
import { Icon, type IconName } from './Icon'
import { IconButton } from './IconButton'
import { MessagesPanel } from './MessagesPanel'
import { PictureSurface } from './PictureSurface'
import { Segments } from './Segments'
import { SidePanel } from './SidePanel'

const SIREN_SECONDS = 10
const ZOOM_STEP = 1.25
const DOUBLE_CLICK_ZOOM = 2

type Panel = 'messages' | 'say' | 'picture'

interface LiveViewProps {
  link: LinkedCamera
  videoRef: RefObject<HTMLVideoElement | null>
  picture: Rect | null
  /** False while a dialog covers the page, so its Escape does not also leave the camera. */
  active: boolean
  backRef: Ref<HTMLButtonElement>
  onBack: () => void
  onSettings: () => void
}

function liveText({ status, connection }: LinkedCamera): string {
  if (connection === 'connecting') return 'Connecting'
  if (!status) return 'Not reachable'
  if (status.cameraUnavailable) return 'Camera unavailable'
  if (status.sirenActive) return 'Siren is on'
  if (status.speaking) return 'Saying a message'
  if (status.people > 0) return status.people === 1 ? 'Person in view' : `${status.people} people in view`
  return status.motion ? 'Motion' : 'Live'
}

function whyNoSound(settings: CameraSettings | null): string {
  if (settings && !settings.micAllowed) return 'To listen, allow the microphone in the Perch app on the camera phone.'
  if (settings && !settings.viewersCanHear) return "Live sound is off. Turn it on in this camera's settings."
  return 'This camera has no live sound right now.'
}

/** Everything over the live picture of one camera. */
export function LiveView(props: LiveViewProps) {
  return accessOf(props.link) ? <FamilyView {...props} /> : <OwnerView key={props.link.pairing?.id} {...props} />
}

function FamilyView({ link, active, backRef, onBack, videoRef }: LiveViewProps) {
  useEffect(() => {
    const back = (event: KeyboardEvent) => {
      if (active && event.key === 'Escape' && !document.fullscreenElement) onBack()
    }
    window.addEventListener('keydown', back)
    return () => window.removeEventListener('keydown', back)
  }, [active, onBack])
  return (
    <div className="overlay">
      <header className="live-header">
        <IconButton ref={backRef} icon="back" label="Back" onClick={onBack} />
        <div className="live-title"><h2>{link.camera.name}</h2><p>View only</p></div>
        <DisplayControls videoRef={videoRef} />
      </header>
    </div>
  )
}

function OwnerView({ link, videoRef, picture, active, backRef, onBack, onSettings }: LiveViewProps) {
  const { camera, client, status, whepUrl, tunnel } = link
  const { run, notice, say, fail } = useCommands(link)
  const { zoom, exposure, zooming, adjust } = useAdjust(link, fail)
  const { settings, error: settingsError, save } = useSettings(client, active)
  const canHear = status?.canHear ?? false
  const sound = useSound(whepUrl, camera.token, canHear, tunnel, client?.networkSignal, client?.signal)
  const [panel, setPanel] = useState<Panel | null>(null)
  const [confirming, setConfirming] = useState<'siren' | 'restart' | null>(null)
  const [boxes, setBoxes] = useState(loadBoxes)
  const speaker = useRef<HTMLAudioElement>(null)
  const talkPossible = canTalk()
  const idle = useIdle(active && !panel && !confirming && sound.talk === 'off')

  // Confirmations belong to a connection. Drafts stay with this pairing through reconnects.
  useEffect(() => setConfirming(null), [client])

  const limits = status?.limits
  const canZoom = limits !== undefined && limits.maxZoom > limits.minZoom
  const canExpose = limits !== undefined && limits.maxExposure > limits.minExposure
  const zoomTo = (value: number) => {
    if (!client || !limits || !canZoom) return
    const next = Math.round(Math.min(limits.maxZoom, Math.max(limits.minZoom, value)) * 100) / 100
    if (next !== zoom) adjust({ zoom: next })
  }

  useEffect(() => {
    if (!active || confirming) return
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || document.fullscreenElement) return
      if (panel) setPanel(null)
      else onBack()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  })

  const lightOn = status?.flashlight ?? false
  const sirenOn = status?.sirenActive ?? false
  const paused = status?.paused ?? false
  const offline = !client
  const toggle = (next: Panel) => setPanel(panel === next ? null : next)

  const problem = notice?.failed ? notice.text : (sound.error ?? settingsError)
  const text = liveText(link)

  return (
    <>
      {picture && (
        <PictureSurface
          picture={picture}
          objects={boxes && !zooming && !status?.cameraUnavailable ? (status?.objects ?? []) : []}
          onFocus={focus => void run('focus', api => api.adjustCamera({ focus }))}
          onDoubleClick={() => zoomTo(zoom > (limits?.minZoom ?? 1) * 1.05 ? Math.max(1, limits?.minZoom ?? 1) : DOUBLE_CLICK_ZOOM)}
          onWheel={factor => zoomTo(zoom * factor)}
        />
      )}
      <Speaker
        ref={speaker}
        stream={sound.stream}
        on={sound.listening}
        onBlocked={() => {
          sound.setListening(false)
          say('This browser blocked the sound. Try Listen again.', true)
        }}
      />

      <div className={idle ? 'overlay idle' : 'overlay'}>
        <header className="live-header">
          <IconButton ref={backRef} icon="back" label="Back" onClick={onBack} />
          <div className="live-title">
            <h2>{camera.name}</h2>
            <p>
              <span className={status ? 'dot on' : 'dot'} />
              {[text, status?.recordingGap && 'Not recording', paused && 'recording paused', status?.night && 'night'].filter(Boolean).join(', ')}
            </p>
          </div>
          <DisplayControls videoRef={videoRef} />
          <IconButton icon="settings" label="Settings" onClick={onSettings} />
        </header>

        <div className="live-controls">
          {/* Both stay here, so a screen reader hears what is put into them. */}
          <p role="status" className="live-notice">
            {notice && !notice.failed ? notice.text : ''}
          </p>
          <p role="alert" className="live-notice failed">
            {problem ?? ''}
          </p>

          {canZoom && (
            <div className="zoom" role="group" aria-label="Zoom">
              <IconButton icon="minus" label="Zoom out" className="plain" onClick={() => zoomTo(zoom / ZOOM_STEP)} />
              {/* Each step multiplies, so the slider feels the same at both ends. */}
              <input
                type="range"
                aria-label="Zoom"
                min={Math.log(limits.minZoom)}
                max={Math.log(limits.maxZoom)}
                step={0.01}
                value={Math.log(zoom)}
                aria-valuetext={`${zoom.toFixed(1)} times`}
                disabled={offline}
                onChange={event => zoomTo(Math.exp(Number(event.target.value)))}
              />
              <IconButton icon="plus" label="Zoom in" className="plain" onClick={() => zoomTo(zoom * ZOOM_STEP)} />
              <output>{zoom.toFixed(1)}×</output>
            </div>
          )}

          {/* aria-disabled instead of disabled: a disabled button would lose the keyboard focus. */}
          <div className="dock" role="group" aria-label={`Controls for ${camera.name}`}>
            <div className="dock-group">
              <Control
                icon="boxes"
                label="Boxes"
                name="Boxes around people, pets and vehicles"
                pressed={boxes}
                calm
                onClick={() => {
                  saveBoxes(!boxes)
                  setBoxes(!boxes)
                }}
              />
              <Control
                icon="light"
                label="Light"
                pressed={lightOn}
                disabled={offline}
                missing={!limits?.light}
                onClick={() => {
                  if (status && !limits?.light) return say('This camera has no light.', true)
                  void run('light', api => api.setFlashlight(!lightOn), { expected: { flashlight: !lightOn } })
                }}
              />
              <Control
                icon="flip"
                label="Flip"
                name="Flip camera"
                disabled={offline}
                onClick={() => void run('flip', api => api.flipCamera(), { done: 'The camera flips when the current clip ends.' })}
              />
            </div>
            <div className="dock-group main">
              <Control
                icon={canHear ? 'listen' : 'muted'}
                label={sound.listening && sound.state !== 'live' ? 'Connecting' : 'Listen'}
                name="Listen"
                pressed={sound.listening}
                disabled={offline}
                missing={!canHear}
                onClick={() => {
                  if (!canHear) return void (status && say(whyNoSound(settings), true))
                  // Some browsers only play sound on an element that a tap started, and the sound comes later.
                  if (!sound.listening) speaker.current?.play().catch(() => undefined)
                  sound.setListening(!sound.listening)
                }}
              />
              {talkPossible ? (
                <TalkButton talk={sound.talk} disabled={offline} start={() => void sound.startTalking()} stop={sound.stopTalking} />
              ) : (
                <Control big icon="type" label="Say" name="Say something" expanded={panel === 'say'} onClick={() => toggle('say')} />
              )}
              <Control icon="messages" label="Messages" expanded={panel === 'messages'} onClick={() => toggle('messages')} />
            </div>
            <div className="dock-group">
              <Control
                icon="siren"
                label={sirenOn ? 'Stop siren' : 'Siren'}
                alarm={sirenOn}
                disabled={offline}
                onClick={() => {
                  if (sirenOn) void run('siren', api => api.stopSiren(), { expected: { sirenActive: false } })
                  else if (client) setConfirming('siren')
                }}
              />
              <Control
                icon={paused ? 'record' : 'pause'}
                label={paused ? 'Resume' : 'Pause'}
                name={paused ? 'Resume recording' : 'Pause recording'}
                disabled={offline}
                onClick={() => {
                  // Apply pause and availability together from the camera's reply.
                  void run('recording', api => api.setRecording(paused), {
                    done: paused ? 'Resume requested.' : undefined,
                  })
                }}
              />
              <Control icon="picture" label="Picture" expanded={panel === 'picture'} onClick={() => toggle('picture')} />
            </div>
          </div>
        </div>
      </div>

      {(panel === 'messages' || panel === 'say') && (
        <MessagesPanel
          key={panel}
          client={client}
          cameraName={camera.name}
          insteadOfTalking={!talkPossible}
          focusField={panel === 'say'}
          onClose={() => setPanel(null)}
        />
      )}
      {panel === 'picture' && (
        <SidePanel title="Picture" onClose={() => setPanel(null)}>
          {canExpose && (
            <label className="panel-field">
              <span>Brightness</span>
              <input
                type="range"
                min={limits.minExposure}
                max={limits.maxExposure}
                step={1}
                value={exposure}
                disabled={offline}
                onChange={event => adjust({ exposure: Number(event.target.value) })}
              />
            </label>
          )}
          <div className="panel-field">
            <span>Night mode</span>
            <Segments
              label="Night mode"
              value={settings?.nightMode}
              options={NIGHT_OPTIONS}
              disabled={!client || !settings}
              onChange={nightMode => save({ nightMode })}
            />
            <p className="muted">Auto changes to night settings when it gets dark.</p>
          </div>
          <div className="panel-field">
            <span>Something stuck?</span>
            <button className="button" aria-disabled={offline} onClick={() => client && setConfirming('restart')}>
              <Icon name="restart" size={20} />
              Restart camera
            </button>
          </div>
        </SidePanel>
      )}

      {confirming === 'siren' && (
        <ConfirmDialog
          title="Sound the siren?"
          text={`${camera.name} plays a loud alarm for ${SIREN_SECONDS} seconds.`}
          confirm="Sound siren"
          onCancel={() => setConfirming(null)}
          onConfirm={() => {
            setConfirming(null)
            void run('siren', api => api.startSiren(SIREN_SECONDS), { expected: { sirenActive: true } })
          }}
        />
      )}
      {confirming === 'restart' && (
        <ConfirmDialog
          title="Restart the camera?"
          text={`The picture of ${camera.name} stops for a few seconds.`}
          confirm="Restart"
          onCancel={() => setConfirming(null)}
          onConfirm={() => {
            setConfirming(null)
            void run('restart', api => api.restartCamera(), { done: 'The camera starts again.' })
          }}
        />
      )}
    </>
  )
}

export const NIGHT_OPTIONS: readonly (readonly [NightMode, string])[] = [
  ['AUTO', 'Auto'],
  ['ON', 'On'],
  ['OFF', 'Off'],
]

interface ControlProps {
  icon: IconName
  /** The word under the button. */
  label: string
  /** The spoken name, when the word alone is not clear enough. */
  name?: string
  pressed?: boolean
  expanded?: boolean
  disabled?: boolean
  /** Looks switched off, but a press says why. */
  missing?: boolean
  /** On is the normal state, so it does not stand out. */
  calm?: boolean
  alarm?: boolean
  big?: boolean
  onClick: () => void
}

function Control({ icon, label, name = label, pressed, expanded, disabled = false, missing, calm, alarm, big, onClick }: ControlProps) {
  const looks = { big, alarm, calm, missing }
  return (
    <button
      type="button"
      className={['control', ...Object.entries(looks).flatMap(([look, on]) => (on ? [look] : []))].join(' ')}
      aria-label={name}
      aria-pressed={pressed}
      aria-expanded={expanded}
      aria-disabled={disabled}
      onClick={onClick}
    >
      <span className="control-disc">
        <Icon name={icon} size={big ? 30 : 24} />
      </span>
      <span className="control-label">{label}</span>
    </button>
  )
}

const TALK_LABEL: Record<Talk, string> = { off: 'Talk', connecting: 'Connecting', on: 'Speak now' }

interface TalkButtonProps {
  talk: Talk
  disabled: boolean
  start: () => void
  stop: () => void
}

function TalkButton({ talk, disabled, start, stop }: TalkButtonProps) {
  const press = usePressToTalk(talk !== 'off', () => !disabled && start(), stop)
  return (
    <button
      type="button"
      className={`control big talk ${talk}`}
      aria-label="Talk"
      aria-pressed={talk !== 'off'}
      aria-disabled={disabled}
      title="Hold to talk, or tap to start and stop"
      {...press}
    >
      <span className="control-disc">
        <Icon name="mic" size={30} />
      </span>
      <span className="control-label" aria-live="polite">
        {TALK_LABEL[talk]}
      </span>
    </button>
  )
}

interface SpeakerProps {
  stream: MediaStream | null
  on: boolean
  onBlocked: () => void
  ref: RefObject<HTMLAudioElement | null>
}

/** Silent while you only talk. */
function Speaker({ stream, on, onBlocked, ref }: SpeakerProps) {
  const blocked = useRef(onBlocked)
  blocked.current = onBlocked

  useEffect(() => {
    const audio = ref.current
    if (!audio) return
    audio.srcObject = stream
    audio.muted = !on
    if (stream && on) {
      audio.play().catch(error => {
        if (error instanceof DOMException && error.name === 'NotAllowedError') blocked.current()
      })
    }
  }, [ref, stream, on])

  return <audio ref={ref} data-testid="speaker" />
}

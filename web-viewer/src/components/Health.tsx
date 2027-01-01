import type { ReactNode } from 'react'
import { accessOf, type LinkedCamera } from '../hooks/useCameraLinks'
import { NETWORK_PAUSED } from '../lib/cameraLink'
import { formatBytes, formatTime } from '../lib/format'

const restartReasons = {
  camera_closed: 'camera closed',
  frames_stalled: 'video frames stopped',
  recording_stalled: 'recording stalled',
}

const connectionText = {
  connecting: 'Connecting',
  offline: 'Offline · retrying',
  paused: NETWORK_PAUSED,
  unauthorized: 'New pairing code needed',
  rate_limited: 'Too many attempts · retrying',
  online: 'Online',
}

function warnings(link: LinkedCamera) {
  const { status } = link
  if (accessOf(link)) return []
  if (!status) return []
  const { battery, storage, backup } = status
  return [
    status.cameraUnavailable && 'Camera unavailable',
    status.recordingGap && 'Not recording',
    status.paused && 'Recording paused',
    status.throttled && 'Performance limited',
    battery && !battery.charging && (battery.percent ?? 100) <= 20 && 'Low battery',
    storage && storage.freeBytes < 1024 ** 3 && 'Less than 1 GB free',
    backup?.state === 'needs_auth' && 'Reconnect Drive',
    backup?.issue === 'full' && 'Drive is full',
    backup?.issue === 'failed' && 'Check backup on the camera',
  ].filter(Boolean)
}

interface Props {
  links: LinkedCamera[]
  bar: ReactNode
  onOpen: (id: string) => void
  onManage: (id: string) => void
}

export function Health({ links, bar, onOpen, onManage }: Props) {
  const online = links.filter(link => link.status).length
  const attention = links.filter(link => !link.status || warnings(link).length).length
  return (
    <main className="health">
      {bar}
      <h2>Camera health</h2>
      <p className="muted">{online} of {links.length} online · {attention} {attention === 1 ? 'needs' : 'need'} attention</p>
      <div className="health-grid">
        {links.map(link => {
          const { camera, status, connection } = link
          const { battery, storage, backup } = status ?? {}
          const issues = warnings(link)
          return (
            <article key={camera.id}>
              <header>
                <h3>{camera.name}</h3>
                <span><i className={status ? 'dot on' : 'dot'} /> {connectionText[connection]}</span>
              </header>
              {issues.length > 0 && <p className="error">{issues.join(' · ')}</p>}
              {accessOf(link) && <p className="muted">Family camera · view only</p>}
              {status && !accessOf(link) && (
                <>
                  <dl>
                    <dt>Recording</dt>
                    <dd>{status.paused ? 'Paused' : status.recording ? 'Recording' : status.cameraUnavailable || status.recordingGap ? 'Not recording' : 'Standby'} · {status.videoQuality}</dd>
                    {status.autoRestarts != null && status.autoRestarts > 0 && (
                      <>
                        <dt title="Attempts since the camera service started">Auto restarts</dt>
                        <dd>{status.autoRestarts} {status.autoRestarts === 1 ? 'attempt' : 'attempts'}
                          {status.lastAutoRestart && ' · Last: ' + restartReasons[status.lastAutoRestart]}
                        </dd>
                      </>
                    )}
                    <dt>Battery</dt>
                    <dd>{battery?.percent == null ? 'Unknown' : battery.percent + '%'}
                      {battery?.charging && ' · charging'}
                      {battery?.temperatureC != null && ' · ' + battery.temperatureC + ' °C'}
                    </dd>
                    <dt>Phone free</dt>
                    <dd>{storage ? formatBytes(storage.freeBytes) : 'Unknown'}</dd>
                    <dt>Clips</dt>
                    <dd>{storage ? formatBytes(storage.usedBytes) + ' of ' + formatBytes(storage.limitBytes) : 'Unknown'}</dd>
                    <dt>Drive</dt>
                    <dd>{!backup ? 'Unknown' : backup.state === 'connected'
                      ? (backup.autoUpload ? 'Auto' : 'Manual') + ' · ' + backup.pending + ' pending'
                      : backup.state === 'needs_auth' ? 'Sign in again' : 'Disconnected'}</dd>
                  </dl>
                  <p className="muted">Updated {formatTime(status.timestamp, true)} · Viewers {status.viewers}</p>
                </>
              )}
              <div className="chips small">
                {!accessOf(link) && <button onClick={() => onManage(camera.id)}>Manage</button>}
                {status && <button onClick={() => onOpen(camera.id)}>Watch live</button>}
              </div>
            </article>
          )
        })}
      </div>
    </main>
  )
}

import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { flushSync } from 'react-dom'
import { AccountGate, SignOut, useAccount } from './components/AccountGate'
import { DayView, TODAY, type DayPlace } from './components/DayView'
import { Health } from './components/Health'
import { PairForm } from './components/PairForm'
import { SettingsPanel } from './components/SettingsPanel'
import { Toasts, type Toast } from './components/Toasts'
import { ViewBar } from './components/ViewBar'
import { Wall } from './components/Wall'
import { useAlerts } from './hooks/useAlerts'
import { canReadEvents, useCameraLinks, type Invalidated } from './hooks/useCameraLinks'
import type { News } from './hooks/useDayEvents'
import { useEventStreams } from './hooks/useEventStreams'
import { usePageInUse } from './hooks/usePageInUse'
import {
  loadCameras, loadMode, pairingKey, parseStoredCameras, saveCameras, saveMode, STORAGE_KEY, withCamera,
  type Camera, type Mode,
} from './lib/cameras'
import { isQuiet, startOfDay } from './lib/day'

/** A click on a newer alert shows what happens there now, and on an older one what happened then. */
const STILL_GOING_ON_MS = 60_000

/** The saved cameras. A second tab of this page sees every change too. */
function useCameras(storageKey: string) {
  const [{ cameras, invalidated }, setList] = useState<{ cameras: Camera[]; invalidated?: Invalidated }>(
    () => ({ cameras: loadCameras(storageKey) }),
  )
  const [saveFailed, setSaveFailed] = useState(false)
  const latest = useRef(cameras)

  const change = useCallback((edit: (cameras: Camera[]) => Camera[]) => {
    const next = edit(latest.current)
    if (next === latest.current) return
    latest.current = next
    setSaveFailed(!saveCameras(latest.current, storageKey))
    setList({ cameras: next })
  }, [storageKey])

  useEffect(() => {
    const onStorage = (event: StorageEvent) => {
      if (event.key !== null && event.key !== storageKey) return
      // Storage may already be back at A when the A → B event arrives. Only use that event to retire links.
      const before = event.oldValue === null ? latest.current : parseStoredCameras(event.oldValue)
      const after = new Map(parseStoredCameras(event.newValue).map(camera => [pairingKey(camera), camera.hosts]))
      const invalidated: Invalidated = new Map()
      for (const camera of before) {
        const key = pairingKey(camera)
        const hosts = after.get(key)
        if (!hosts) invalidated.set(key, null)
        else if (camera.hosts.some(host => !hosts.includes(host))) invalidated.set(key, hosts)
      }
      latest.current = loadCameras(storageKey)
      flushSync(() => setList({ cameras: latest.current, invalidated }))
    }
    window.addEventListener('storage', onStorage)
    return () => window.removeEventListener('storage', onStorage)
  }, [storageKey])

  return { cameras, invalidated, change, saveFailed }
}

export function App() {
  return <AccountGate><Viewer /></AccountGate>
}

function Viewer() {
  const account = useAccount()
  const storageKey = account ? STORAGE_KEY + '.' + account.id : STORAGE_KEY
  return <CameraViewer key={storageKey} storageKey={storageKey} />
}

function CameraViewer({ storageKey }: { storageKey: string }) {
  const { cameras, invalidated, change, saveFailed } = useCameras(storageKey)
  const [mode, setMode] = useState<Mode>(loadMode)
  const [settingsOpen, setSettingsOpen] = useState(false)
  const [selectedId, setSelectedId] = useState<string | null>(null)
  /** The camera that fills the page. Going back shows the wall or the day again. */
  const [liveId, setLiveId] = useState<string | null>(null)
  const [place, setPlace] = useState<DayPlace>(TODAY)
  const [news, setNews] = useState<News>({})
  const cameFromLive = useRef(false)

  /** A camera reported a new name or new addresses. It must not bring back a removed or re-paired one. */
  const learn = useCallback(
    (updated: Camera, previous: Camera) =>
      change(all => all.includes(previous) ? withCamera(all, updated) : all),
    [change],
  )
  const links = useCameraLinks(cameras, learn, invalidated)
  const add = (camera: Camera) => change(all => withCamera(all, camera))

  const showMode = (next: Mode) => {
    saveMode(next)
    setMode(next)
  }
  const openLive = (id: string) => {
    setSelectedId(id)
    setLiveId(id)
  }
  const openAlert = ({ key, cameraId, event, signal }: Toast) => {
    if (signal.aborted) return
    alerts.close(key)
    setSettingsOpen(false)
    if (event.type !== 'MESSAGE' && !isQuiet(event) && Date.now() - event.timestamp < STILL_GOING_ON_MS) {
      setPlace(old => ({ ...old, openKey: null }))
      return openLive(cameraId)
    }
    const day = startOfDay(event.timestamp)
    setLiveId(null)
    setSelectedId(cameraId)
    showMode('day')
    // A visitor's message plays in the list, and a notice of the camera has nothing to open.
    const openKey = event.type === 'MESSAGE' || isQuiet(event) ? null : `${cameraId}:${event.id}`
    setPlace({ pastDay: day === startOfDay(Date.now()) ? null : day, openKey })
  }

  const alerts = useAlerts(openAlert)
  const inUse = usePageInUse()
  const hear = inUse || (alerts.settings.system && alerts.settings.choice !== 'off')
  const refresh = (id: string) => setNews(all => ({ ...all, [id]: (all[id] ?? 0) + 1 }))
  const eventLinks = links.filter(canReadEvents)
  useEventStreams(eventLinks, hear, {
    onEvent: (cameraId, event, signal) => {
      refresh(cameraId)
      const camera = cameras.find(({ id }) => id === cameraId)
      if (camera) alerts.announce({
        key: `${cameraId}:${event.id}`, cameraId, cameraName: camera.name, event, signal,
      }, liveId === cameraId)
    },
    onReconnect: refresh,
  })

  // DayView unmounts with the last camera, so it cannot clear the saved selection itself.
  useLayoutEffect(() => {
    const { openKey } = place
    if (openKey && !cameras.some(camera => openKey.startsWith(camera.id + ':'))) {
      setPlace({ ...place, openKey: null })
    }
  }, [cameras, place])

  const empty = cameras.length === 0
  const live = cameras.some(({ id }) => id === liveId) ? liveId : null
  const look = empty ? 'day' : live ? 'wall' : mode
  useEffect(() => {
    document.documentElement.dataset.look = look
  }, [look])

  useEffect(() => {
    cameFromLive.current = live !== null
  }, [live])

  if (empty) {
    return (
      <main className="first-run">
        <h1>Perch</h1>
        <p className="lead">Your old phones, watching your home. Add the first one to begin.</p>
        <PairForm onAdd={add} />
        <SignOut />
      </main>
    )
  }

  const selected = live ?? selectedId ?? cameras[0].id
  const reorder = (source: string, target: string) => change(all => {
    const from = all.findIndex(camera => camera.id === source)
    const to = all.findIndex(camera => camera.id === target)
    if (from < 0 || to < 0 || from === to) return all
    const next = [...all]
    next.splice(to, 0, ...next.splice(from, 1))
    return next
  })
  const chooseMode = (next: Mode) => {
    showMode(next)
    setPlace(TODAY)
  }
  const openSettings = () => setSettingsOpen(true)
  const bar = <ViewBar mode={mode} onMode={chooseMode} onSettings={openSettings} />

  return (
    <>
      <div className="page" inert={settingsOpen}>
        {saveFailed && (
          <p role="alert" className="save-failed">
            This browser can't save your cameras. You will need their codes again next time.
          </p>
        )}
        {mode === 'wall' || live ? (
          <Wall
            links={links}
            bar={bar}
            openId={live}
            onReorder={reorder}
            onOpen={openLive}
            onBack={() => setLiveId(null)}
            onSettings={openSettings}
            active={!settingsOpen}
          />
        ) : mode === 'health' ? (
          <Health links={links} bar={bar} onOpen={openLive} onManage={id => {
            setSelectedId(id)
            openSettings()
          }} />
        ) : (
          <DayView
            links={links}
            selectedId={selected}
            onSelect={setSelectedId}
            onOpenLive={openLive}
            place={place}
            onPlace={setPlace}
            news={news}
            bar={bar}
            fromLive={cameFromLive.current}
          />
        )}
      </div>
      <Toasts
        toasts={alerts.toasts.filter(toast => eventLinks.some(link => link.pairing?.signal === toast.signal))}
        clientFor={id => eventLinks.find(({ camera }) => camera.id === id)?.client ?? null}
        onOpen={openAlert}
        onClose={alerts.close}
      />
      {settingsOpen && (
        <SettingsPanel
          links={links}
          initialId={selected}
          alerts={alerts.settings}
          onAlerts={alerts.change}
          onAdd={add}
          onRemove={id => {
            if (cameras.length === 1) setSettingsOpen(false)
            change(all => all.filter(camera => camera.id !== id))
          }}
          onRename={(id, name) => change(all => all.map(camera => (camera.id === id ? { ...camera, name } : camera)))}
          onClose={() => setSettingsOpen(false)}
        />
      )}
    </>
  )
}

export default App

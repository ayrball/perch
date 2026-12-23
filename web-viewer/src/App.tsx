import { useCallback, useEffect, useRef, useState } from 'react'
import { DayView } from './components/DayView'
import { PairForm } from './components/PairForm'
import { SettingsPanel } from './components/SettingsPanel'
import { ViewBar } from './components/ViewBar'
import { Wall } from './components/Wall'
import { useCameraLinks } from './hooks/useCameraLinks'
import { loadCameras, loadMode, saveCameras, saveMode, STORAGE_KEY, withCamera, type Camera, type Mode } from './lib/cameras'

/** The saved cameras. A second tab of this page sees every change too. */
function useCameras() {
  const [cameras, setCameras] = useState(loadCameras)
  const [saveFailed, setSaveFailed] = useState(false)
  const latest = useRef(cameras)

  const change = useCallback((edit: (cameras: Camera[]) => Camera[]) => {
    latest.current = edit(latest.current)
    setSaveFailed(!saveCameras(latest.current))
    setCameras(latest.current)
  }, [])

  useEffect(() => {
    const onStorage = (event: StorageEvent) => {
      if (event.key !== null && event.key !== STORAGE_KEY) return
      latest.current = loadCameras()
      setCameras(latest.current)
    }
    window.addEventListener('storage', onStorage)
    return () => window.removeEventListener('storage', onStorage)
  }, [])

  return { cameras, change, saveFailed }
}

export function App() {
  const { cameras, change, saveFailed } = useCameras()
  const [mode, setMode] = useState<Mode>(loadMode)
  const [settingsOpen, setSettingsOpen] = useState(false)
  const [selectedId, setSelectedId] = useState<string | null>(null)

  /** A camera reported a new name or new addresses. It must not bring back a removed or re-paired one. */
  const learn = useCallback(
    (updated: Camera) =>
      change(all => all.map(camera => (camera.id === updated.id && camera.token === updated.token ? updated : camera))),
    [change],
  )
  const links = useCameraLinks(cameras, learn)
  const add = (camera: Camera) => change(all => withCamera(all, camera))

  const empty = cameras.length === 0
  const look = empty ? 'day' : mode
  useEffect(() => {
    document.documentElement.dataset.look = look
  }, [look])

  if (empty) {
    return (
      <main className="first-run">
        <h1>Perch</h1>
        <PairForm onAdd={add} />
      </main>
    )
  }

  const selected = selectedId ?? cameras[0].id
  const bar = (
    <ViewBar
      mode={mode}
      onMode={next => {
        saveMode(next)
        setMode(next)
      }}
      onSettings={() => setSettingsOpen(true)}
    />
  )

  return (
    <>
      <div className="page" inert={settingsOpen}>
        {saveFailed && (
          <p role="alert" className="save-failed">
            This browser can't save your cameras. You will need their codes again next time.
          </p>
        )}
        {mode === 'wall' ? (
          <Wall links={links} bar={bar} active={!settingsOpen} />
        ) : (
          <DayView links={links} selectedId={selected} onSelect={setSelectedId} bar={bar} />
        )}
      </div>
      {settingsOpen && (
        <SettingsPanel
          links={links}
          initialId={selected}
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

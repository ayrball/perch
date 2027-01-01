import { useEffect, useRef, useState, type ReactNode } from 'react'
import { accessOf, type LinkedCamera } from '../hooks/useCameraLinks'
import { gridSpans, wallRows } from '../lib/grid'
import { Segments } from './Segments'
import { LiveVideo } from './LiveVideo'
import { LiveView } from './LiveView'

interface WallProps {
  links: LinkedCamera[]
  bar: ReactNode
  /** The camera that fills the page, or null for all of them. */
  openId: string | null
  onOpen: (cameraId: string) => void
  onBack: () => void
  onSettings: () => void
  /** False while a dialog covers the wall. */
  active: boolean
  onReorder: (source: string, target: string) => void
}

function useSize() {
  const ref = useRef<HTMLDivElement>(null)
  const [size, setSize] = useState({ width: window.innerWidth, height: window.innerHeight })
  useEffect(() => {
    if (!ref.current) return
    const observer = new ResizeObserver(([entry]) => {
      const { width, height } = entry.contentRect
      setSize({ width, height })
    })
    observer.observe(ref.current)
    return () => observer.disconnect()
  }, [])
  return { ref, ...size }
}

/** What happens there now, or null when nothing does. */
export function nowText(link: LinkedCamera): string | null {
  if (accessOf(link) === 'live') return null
  const { status } = link
  if (!status || status.cameraUnavailable) return null
  if (status.people > 0) return status.people === 1 ? 'Person' : `${status.people} people`
  return status.motion ? 'Motion' : null
}

const LAYOUT_KEY = 'perch.viewer.layout'
const layouts = [['auto', 'Auto'], ['pair', 'Two columns'], ['stack', 'Stack']] as const
type Layout = typeof layouts[number][0]

function loadLayout(): Layout {
  try {
    const saved = localStorage.getItem(LAYOUT_KEY)
    return layouts.find(([id]) => id === saved)?.[0] ?? 'auto'
  } catch {
    return 'auto'
  }
}

export function Wall({ links, bar, openId, onOpen, onBack, onSettings, active, onReorder }: WallProps) {
  const [layout, setLayout] = useState(loadLayout)
  const [editing, setEditing] = useState(false)
  const [source, setSource] = useState<string | null>(null)
  const [target, setTarget] = useState<string | null>(null)
  const move = (id: string) => {
    if (source && id !== source) onReorder(source, id)
    setSource(null)
    setTarget(null)
  }
  const chooseLayout = (value: Layout) => {
    setLayout(value)
    try {
      localStorage.setItem(LAYOUT_KEY, value)
    } catch {
      // This tab still keeps the layout.
    }
  }
  const { ref, width, height } = useSize()
  const tiles = useRef(new Map<string, HTMLButtonElement>())
  const backButton = useRef<HTMLButtonElement>(null)
  const wasOpen = useRef<string | null>(null)

  const open = links.find(({ camera }) => camera.id === openId) ?? null
  // The opened camera keeps its tile, so its video goes on without connecting again.
  const shown = open ? [open] : links
  const count = shown.length
  const rows = layout === 'stack' ? Array<number>(count).fill(1)
    : layout === 'pair' ? Array.from({ length: Math.ceil(count / 2) }, (_, i) => Math.min(2, count - i * 2))
    : wallRows(count, width, height)
  const { columns, spans } = gridSpans(rows)
  const movable = !open && count > 1

  const shownId = open?.camera.id ?? null
  useEffect(() => {
    if (shownId) backButton.current?.focus()
    else if (wasOpen.current) tiles.current.get(wasOpen.current)?.focus()
    wasOpen.current = shownId
  }, [shownId])

  return (
    <main className={open ? 'wall open' : 'wall'}>
      {!open && bar}
      {movable && (
        <div className="wall-tools">
          <Segments label="Layout" options={layouts} value={layout} onChange={chooseLayout} />
          <button aria-pressed={editing} onClick={() => {
            setEditing(!editing)
            setSource(null)
          }}>{editing ? 'Done' : 'Reorder'}</button>
          {editing && <p role="status">{source ? 'Choose a destination.' : 'Drag a camera or select it, then select its destination.'}</p>}
        </div>
      )}
      <div ref={ref} className="wall-grid" style={{ gridTemplateColumns: `repeat(${columns}, minmax(0, 1fr))` }}>
        {shown.map((link, index) => {
          const { camera, status } = link
          const now = nowText(link)
          const person = now !== null && (status?.people ?? 0) > 0
          return (
            <div
              key={camera.id}
              className={person && !open ? 'tile person' : 'tile'}
              data-testid="tile"
              data-moving={source === camera.id}
              data-target={target === camera.id}
              draggable={movable}
              onDragStart={e => {
                if (!movable) return e.preventDefault()
                e.dataTransfer.effectAllowed = 'move'
                e.dataTransfer.setData('text/plain', String(index + 1))
                setSource(camera.id)
              }}
              onDragOver={e => {
                if (!source) return
                e.preventDefault()
                setTarget(camera.id)
              }}
              onDrop={e => {
                e.preventDefault()
                move(camera.id)
              }}
              onDragEnd={() => {
                setTarget(null)
                setSource(null)
              }}
              style={{ gridColumn: `span ${spans[index]}` }}
            >
              <LiveVideo link={link} fit={open ? 'contain' : 'cover'}>
                {open &&
                  ((picture, videoRef) => (
                    <LiveView
                      key={camera.id}
                      link={link}
                      picture={picture}
                      videoRef={videoRef}
                      active={active}
                      backRef={backButton}
                      onBack={onBack}
                      onSettings={onSettings}
                    />
                  ))}
              </LiveVideo>
              {!open && (
                <>
                  <p className="tile-label">
                    <span className={status ? 'dot on' : 'dot'} />
                    <span className="tile-name">{camera.name}</span>
                    {now && <span className="tile-now">{now}</span>}
                  </p>
                  <button
                    ref={element => {
                      if (element) tiles.current.set(camera.id, element)
                      else tiles.current.delete(camera.id)
                    }}
                    className="tile-open"
                    aria-pressed={editing ? source === camera.id : undefined}
                    aria-label={editing ? `Position ${index + 1}, ${camera.name}` : now ? `Open ${camera.name}, ${now.toLowerCase()} now` : `Open ${camera.name}`}
                    onClick={() => {
                      if (!editing || !movable) onOpen(camera.id)
                      else if (source) move(camera.id)
                      else setSource(camera.id)
                    }}
                  />
                </>
              )}
            </div>
          )
        })}
      </div>
    </main>
  )
}

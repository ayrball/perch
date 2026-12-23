import { useEffect, useRef, useState, type ReactNode } from 'react'
import type { LinkedCamera } from '../hooks/useCameraLinks'
import { gridSpans, wallRows } from '../lib/grid'
import { CameraActions } from './CameraActions'
import { LiveVideo } from './LiveVideo'

interface WallProps {
  links: LinkedCamera[]
  bar: ReactNode
  /** False while a dialog covers the wall, so its Escape does not also leave the camera. */
  active: boolean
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

function tileLabel({ camera, status }: LinkedCamera): { text: string; person: boolean } {
  if (status && status.faceCount > 0) return { text: `${camera.name}, person now`, person: true }
  return { text: status?.motion ? `${camera.name}, motion now` : camera.name, person: false }
}

export function Wall({ links, bar, active }: WallProps) {
  const { ref, width, height } = useSize()
  const [openId, setOpenId] = useState<string | null>(null)
  const tiles = useRef(new Map<string, HTMLButtonElement>())
  const backButton = useRef<HTMLButtonElement>(null)
  const returnTo = useRef<string | null>(null)

  const open = links.find(({ camera }) => camera.id === openId) ?? null
  // The opened camera keeps its tile, so its video goes on without connecting again.
  const shown = open ? [open] : links
  const { columns, spans } = gridSpans(wallRows(shown.length, width, height))

  const back = () => {
    returnTo.current = openId
    setOpenId(null)
  }

  useEffect(() => {
    if (openId) backButton.current?.focus()
    else if (returnTo.current) tiles.current.get(returnTo.current)?.focus()
    returnTo.current = null
  }, [openId])

  useEffect(() => {
    if (!openId || !active) return
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') back()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  })

  return (
    <main className="wall">
      <h1 className="visually-hidden">Live cameras</h1>
      {bar}
      <div ref={ref} className="wall-grid" style={{ gridTemplateColumns: `repeat(${columns}, minmax(0, 1fr))` }}>
        {shown.map((link, index) => {
          const { camera } = link
          const { text, person } = tileLabel(link)
          return (
            <div
              key={camera.id}
              className={person ? 'tile person' : 'tile'}
              data-testid="tile"
              style={{ gridColumn: `span ${spans[index]}` }}
            >
              <LiveVideo link={link} fit={open ? 'contain' : 'cover'} />
              <p className="tile-label">{text}</p>
              {!open && (
                <button
                  ref={element => {
                    if (element) tiles.current.set(camera.id, element)
                    else tiles.current.delete(camera.id)
                  }}
                  className="tile-open"
                  aria-label={`Open ${text}`}
                  onClick={() => setOpenId(camera.id)}
                />
              )}
            </div>
          )
        })}
      </div>
      {open && <CameraActions key={open.camera.id} link={open} onBack={back} backRef={backButton} />}
    </main>
  )
}

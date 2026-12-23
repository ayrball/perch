import { useEffect, useRef, useState, type ReactNode } from 'react'
import type { LinkedCamera } from '../hooks/useCameraLinks'
import { gridSpans, wallRows } from '../lib/grid'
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
export function nowText({ status }: LinkedCamera): string | null {
  if (!status) return null
  if (status.people > 0) return status.people === 1 ? 'Person' : `${status.people} people`
  return status.motion ? 'Motion' : null
}

export function Wall({ links, bar, openId, onOpen, onBack, onSettings, active }: WallProps) {
  const { ref, width, height } = useSize()
  const tiles = useRef(new Map<string, HTMLButtonElement>())
  const backButton = useRef<HTMLButtonElement>(null)
  const wasOpen = useRef<string | null>(null)

  const open = links.find(({ camera }) => camera.id === openId) ?? null
  // The opened camera keeps its tile, so its video goes on without connecting again.
  const shown = open ? [open] : links
  const { columns, spans } = gridSpans(wallRows(shown.length, width, height))

  const shownId = open?.camera.id ?? null
  useEffect(() => {
    if (shownId) backButton.current?.focus()
    else if (wasOpen.current) tiles.current.get(wasOpen.current)?.focus()
    wasOpen.current = shownId
  }, [shownId])

  return (
    <main className={open ? 'wall open' : 'wall'}>
      {!open && bar}
      <div ref={ref} className="wall-grid" style={{ gridTemplateColumns: `repeat(${columns}, minmax(0, 1fr))` }}>
        {shown.map((link, index) => {
          const { camera, status } = link
          const now = nowText(link)
          const person = (status?.people ?? 0) > 0
          return (
            <div
              key={camera.id}
              className={person && !open ? 'tile person' : 'tile'}
              data-testid="tile"
              style={{ gridColumn: `span ${spans[index]}` }}
            >
              <LiveVideo link={link} fit={open ? 'contain' : 'cover'}>
                {open &&
                  (picture => (
                    <LiveView
                      key={camera.id}
                      link={link}
                      picture={picture}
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
                    aria-label={now ? `Open ${camera.name}, ${now.toLowerCase()} now` : `Open ${camera.name}`}
                    onClick={() => onOpen(camera.id)}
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

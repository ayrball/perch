import { useEffect, useRef, useState, type MouseEvent } from 'react'
import type { SeenObject } from '../lib/api'
import { pointIn, type Rect } from '../lib/videoRect'

/** A second click within this time zooms, so the first one waits before it moves the focus. */
export const DOUBLE_CLICK_MS = 250
const RING_MS = 1200

interface PictureSurfaceProps {
  picture: Rect
  objects: SeenObject[]
  onFocus: (point: { x: number; y: number }) => void
  onDoubleClick: () => void
  /** Zoom in or out by this factor. */
  onWheel: (factor: number) => void
}

/** Lies exactly over the picture, without the black edges: click to focus, double click and wheel to zoom. */
export function PictureSurface({ picture, objects, onFocus, onDoubleClick, onWheel }: PictureSurfaceProps) {
  const ref = useRef<HTMLButtonElement>(null)
  const click = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  const [ring, setRing] = useState<{ x: number; y: number; id: number } | null>(null)
  const onWheelRef = useRef(onWheel)
  onWheelRef.current = onWheel

  useEffect(() => {
    const surface = ref.current
    if (!surface) return
    // React adds wheel listeners that can't stop the page from scrolling.
    const listen = (event: WheelEvent) => {
      event.preventDefault()
      onWheelRef.current(Math.exp(-event.deltaY * (event.deltaMode === 0 ? 0.0015 : 0.05)))
    }
    surface.addEventListener('wheel', listen, { passive: false })
    return () => {
      surface.removeEventListener('wheel', listen)
      clearTimeout(click.current)
    }
  }, [])

  useEffect(() => {
    if (!ring) return
    const timer = setTimeout(() => setRing(null), RING_MS)
    return () => clearTimeout(timer)
  }, [ring])

  const focusAt = (point: { x: number; y: number }) => {
    setRing(old => ({ ...point, id: (old?.id ?? 0) + 1 }))
    onFocus(point)
  }

  const onClick = (event: MouseEvent<HTMLButtonElement>) => {
    clearTimeout(click.current)
    // From the keyboard there is no place, so the middle is used.
    if (event.detail === 0) return focusAt({ x: 0.5, y: 0.5 })
    if (event.detail > 1) return
    const { left, top, width, height } = event.currentTarget.getBoundingClientRect()
    const point = pointIn({ left, top, width, height }, event.clientX, event.clientY)
    click.current = setTimeout(() => focusAt(point), DOUBLE_CLICK_MS)
  }

  return (
    <div className="surface" style={picture}>
      <button
        ref={ref}
        type="button"
        className="surface-button"
        aria-label="Focus on the middle of the picture"
        onClick={onClick}
        onDoubleClick={onDoubleClick}
      />
      {objects.map(({ kind, x, y, w, h }, index) => (
        <span
          key={index}
          data-testid="box"
          className={`box ${kind}`}
          style={{ left: `${x * 100}%`, top: `${y * 100}%`, width: `${w * 100}%`, height: `${h * 100}%` }}
        />
      ))}
      {ring && (
        <span key={ring.id} data-testid="ring" className="ring" style={{ left: `${ring.x * 100}%`, top: `${ring.y * 100}%` }} />
      )}
    </div>
  )
}

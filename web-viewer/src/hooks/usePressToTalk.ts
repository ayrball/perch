import { useEffect, useRef, type KeyboardEvent, type MouseEvent, type PointerEvent } from 'react'

/** A shorter press keeps the microphone on until the next one. */
export const HOLD_MS = 300

/** Hold to talk, or tap to start and tap again to stop. The same with Space and Enter. */
export function usePressToTalk(talking: boolean, start: () => void, stop: () => void) {
  const pressedAt = useRef<number | null>(null)
  /** A press already did its work, so the click that follows it must not do it again. */
  const handled = useRef(false)
  const stopRef = useRef(stop)
  stopRef.current = stop

  const down = () => {
    handled.current = true
    if (talking) return stop()
    pressedAt.current = Date.now()
    start()
  }

  const up = () => {
    if (pressedAt.current === null) return
    const held = Date.now() - pressedAt.current >= HOLD_MS
    pressedAt.current = null
    if (held) stop()
  }

  const lost = useRef(() => {
    if (pressedAt.current === null) return
    pressedAt.current = null
    handled.current = false
    stopRef.current()
  }).current

  // Another window takes the release with it, and the microphone must not stay on.
  useEffect(() => {
    window.addEventListener('blur', lost)
    return () => window.removeEventListener('blur', lost)
  }, [lost])

  const isTalkKey = (event: KeyboardEvent) => event.key === ' ' || event.key === 'Enter'

  return {
    onPointerDown: (event: PointerEvent<HTMLElement>) => {
      if (event.button !== 0) return
      event.currentTarget.setPointerCapture?.(event.pointerId)
      down()
    },
    onPointerUp: up,
    onPointerCancel: lost,
    onBlur: lost,
    onKeyDown: (event: KeyboardEvent) => {
      if (!isTalkKey(event)) return
      event.preventDefault()
      if (!event.repeat) down()
    },
    onKeyUp: (event: KeyboardEvent) => {
      if (!isTalkKey(event)) return
      event.preventDefault()
      handled.current = false
      up()
    },
    // Screen readers send only a click.
    onClick: () => {
      if (handled.current) handled.current = false
      else if (talking) stop()
      else start()
    },
    // A long touch must not open a menu.
    onContextMenu: (event: MouseEvent) => event.preventDefault(),
  }
}

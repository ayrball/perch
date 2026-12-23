import { useEffect, useState } from 'react'

export const IDLE_MS = 3000

/** True after the mouse rested for a while. Never on a touch screen, where nothing could bring it back. */
export function useIdle(enabled: boolean): boolean {
  const [idle, setIdle] = useState(false)

  useEffect(() => {
    setIdle(false)
    if (!enabled || !window.matchMedia?.('(hover: hover) and (pointer: fine)').matches) return
    let timer: ReturnType<typeof setTimeout>
    const wake = () => {
      setIdle(false)
      clearTimeout(timer)
      timer = setTimeout(() => setIdle(true), IDLE_MS)
    }
    const signs = ['pointermove', 'pointerdown', 'keydown', 'focusin', 'wheel']
    signs.forEach(sign => window.addEventListener(sign, wake, { passive: true }))
    wake()
    return () => {
      clearTimeout(timer)
      signs.forEach(sign => window.removeEventListener(sign, wake))
    }
  }, [enabled])

  return idle
}

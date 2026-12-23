import { useEffect, useRef, useState, type KeyboardEvent } from 'react'

const FOCUSABLE = 'button:not(:disabled), a[href], input:not(:disabled), select:not(:disabled), textarea:not(:disabled)'

/**
 * Keyboard behaviour of a modal dialog: focus moves in, Tab stays inside, Escape closes, and focus
 * returns to where it was. The dialog element needs tabIndex={-1}.
 */
export function useDialog<T extends HTMLElement>(onClose: () => void) {
  const ref = useRef<T>(null)
  // Read while rendering, because the page behind loses its focus once it becomes inert.
  const [opener] = useState(() => document.activeElement)
  const onCloseRef = useRef(onClose)
  onCloseRef.current = onClose

  useEffect(() => {
    ref.current?.focus()
    // The focused element can disappear, for example a link that is replaced. Escape must still work.
    const onStrayKey = (event: globalThis.KeyboardEvent) => {
      if (event.key === 'Escape' && event.target === document.body) onCloseRef.current()
    }
    document.addEventListener('keydown', onStrayKey)
    return () => {
      document.removeEventListener('keydown', onStrayKey)
      if (opener instanceof HTMLElement && opener.isConnected) opener.focus()
    }
  }, [opener])

  const onKeyDown = (event: KeyboardEvent<T>) => {
    if (event.key === 'Escape') {
      event.stopPropagation()
      onClose()
      return
    }
    if (event.key !== 'Tab' || !ref.current) return
    const items = [...ref.current.querySelectorAll<HTMLElement>(FOCUSABLE)]
    const first = items[0]
    const last = items[items.length - 1]
    const active = document.activeElement
    if (event.shiftKey && (active === first || active === ref.current)) {
      event.preventDefault()
      last?.focus()
    } else if (!event.shiftKey && active === last) {
      event.preventDefault()
      first?.focus()
    }
  }

  return { ref, onKeyDown, tabIndex: -1 }
}

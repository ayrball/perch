import { useEffect, useId, useRef, useState, type ReactNode } from 'react'
import { IconButton } from './IconButton'

/** Beside the live picture, or under it on a narrow screen. The picture stays in view and in use. */
export function SidePanel({ title, onClose, children }: { title: string; onClose: () => void; children: ReactNode }) {
  const id = useId()
  const ref = useRef<HTMLElement>(null)
  // Read while rendering, because a field in the panel can take the focus by itself.
  const [opener] = useState(() => document.activeElement)

  useEffect(() => {
    if (!ref.current?.contains(document.activeElement)) ref.current?.focus()
    return () => {
      if (opener instanceof HTMLElement && opener.isConnected) opener.focus()
    }
  }, [opener])

  return (
    <section ref={ref} tabIndex={-1} className="side-panel" aria-labelledby={id}>
      <header className="side-panel-header">
        <h2 id={id}>{title}</h2>
        <IconButton icon="close" label={`Close ${title.toLowerCase()}`} className="plain" onClick={onClose} />
      </header>
      {children}
    </section>
  )
}

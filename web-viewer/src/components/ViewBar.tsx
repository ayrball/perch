import type { Mode } from '../lib/cameras'

interface ViewBarProps {
  mode: Mode
  onMode: (mode: Mode) => void
  onSettings: () => void
}

const MODES: { id: Mode; label: string }[] = [
  { id: 'wall', label: 'Wall' },
  { id: 'day', label: 'Day' },
]

export function ViewBar({ mode, onMode, onSettings }: ViewBarProps) {
  return (
    <div className="view-bar">
      <div role="group" aria-label="View" className="switch">
        {MODES.map(({ id, label }) => (
          <button key={id} aria-pressed={mode === id} onClick={() => onMode(id)}>
            {label}
          </button>
        ))}
      </div>
      <button onClick={onSettings}>Settings</button>
    </div>
  )
}

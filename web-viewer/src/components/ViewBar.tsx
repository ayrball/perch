import type { Mode } from '../lib/cameras'
import { IconButton } from './IconButton'
import { Segments } from './Segments'

interface ViewBarProps {
  mode: Mode
  onMode: (mode: Mode) => void
  onSettings: () => void
}

const MODES = [
  ['wall', 'Wall'],
  ['day', 'Day'],
  ['health', 'Health'],
] as const

export function ViewBar({ mode, onMode, onSettings }: ViewBarProps) {
  return (
    <header className="view-bar">
      <h1>Perch</h1>
      <Segments label="View" value={mode} options={MODES} onChange={onMode} />
      <IconButton icon="settings" label="Settings" className="plain" onClick={onSettings} />
    </header>
  )
}

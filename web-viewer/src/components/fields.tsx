import { useEffect, useId, useState, type ReactNode } from 'react'

/** Settings that belong together, under one heading. */
export function Group({ title, note, children }: { title: string; note?: ReactNode; children: ReactNode }) {
  const id = useId()
  return (
    <section aria-labelledby={id}>
      <h3 id={id}>{title}</h3>
      {note && <p className="muted">{note}</p>}
      <div className="rows">{children}</div>
    </section>
  )
}

interface RowProps {
  label: string
  htmlFor?: string
  hint?: string
  hintId?: string
  children: ReactNode
}

function Row({ label, htmlFor, hint, hintId, children }: RowProps) {
  return (
    <div className="row">
      <div className="row-label">
        {htmlFor ? <label htmlFor={htmlFor}>{label}</label> : <span>{label}</span>}
        {hint && (
          <p id={hintId} className="muted">
            {hint}
          </p>
        )}
      </div>
      {children}
    </div>
  )
}

interface FieldProps<T> {
  label: string
  hint?: string
  value: T
  disabled?: boolean
  onChange: (value: T) => void
}

interface ChoiceProps<T extends string | number> extends FieldProps<T> {
  options: (readonly [value: T, label: string])[]
}

export function Choice<T extends string | number>({ label, hint, value, options, disabled, onChange }: ChoiceProps<T>) {
  const id = useId()
  return (
    <Row label={label} htmlFor={id} hint={hint} hintId={`${id}-hint`}>
      <select
        id={id}
        value={value}
        disabled={disabled}
        aria-describedby={hint ? `${id}-hint` : undefined}
        onChange={event => onChange(options[event.target.selectedIndex][0])}
      >
        {options.map(([option, text]) => (
          <option key={option} value={option}>
            {text}
          </option>
        ))}
      </select>
    </Row>
  )
}

export function Switch({ label, hint, value, disabled, onChange }: FieldProps<boolean>) {
  const id = useId()
  return (
    <Row label={label} htmlFor={id} hint={hint} hintId={`${id}-hint`}>
      <input
        id={id}
        type="checkbox"
        role="switch"
        className="switch"
        checked={value}
        disabled={disabled}
        aria-describedby={hint ? `${id}-hint` : undefined}
        onChange={event => onChange(event.target.checked)}
      />
    </Row>
  )
}

export const SLIDER_PAUSE_MS = 400

interface SliderProps extends FieldProps<number> {
  min: number
  max: number
  step: number
  unit: string
}

/** Saved when the slider rests, not at every step. */
export function Slider({ label, hint, value, min, max, step, unit, disabled, onChange }: SliderProps) {
  const id = useId()
  // Keep the save callback from the edit. A replacement client must not inherit the timer.
  const [draft, setDraft] = useState<{ value: number; save: SliderProps['onChange'] } | null>(null)

  useEffect(() => {
    if (draft === null) return
    const timer = setTimeout(() => {
      draft.save(draft.value)
      setDraft(null)
    }, SLIDER_PAUSE_MS)
    return () => clearTimeout(timer)
  }, [draft])

  return (
    <Row label={label} htmlFor={id} hint={hint} hintId={`${id}-hint`}>
      <span className="slider">
        <input
          id={id}
          type="range"
          min={min}
          max={max}
          step={step}
          value={draft?.value ?? value}
          disabled={disabled}
          aria-describedby={hint ? `${id}-hint` : undefined}
          onChange={event => setDraft({ value: Number(event.target.value), save: onChange })}
        />
        <output htmlFor={id}>
          {draft?.value ?? value}
          {unit}
        </output>
      </span>
    </Row>
  )
}

/** Something that only the camera phone can change. */
export function ReadOnly({ label, value, hint }: { label: string; value: string; hint?: string }) {
  return (
    <Row label={label} hint={hint}>
      <span className="read-only">{value}</span>
    </Row>
  )
}

/** Saved when you leave the field or press Enter. */
export function NameField({ value, onSave }: { value: string; onSave: (name: string) => void }) {
  const id = useId()
  const [draft, setDraft] = useState<string | null>(null)

  const commit = () => {
    const name = draft?.trim()
    if (name && name !== value) onSave(name)
    setDraft(null)
  }

  return (
    <Row label="Name" htmlFor={id}>
      <input
        id={id}
        type="text"
        maxLength={40}
        autoComplete="off"
        value={draft ?? value}
        onChange={event => setDraft(event.target.value)}
        onBlur={commit}
        onKeyDown={event => {
          if (event.key === 'Enter') commit()
        }}
      />
    </Row>
  )
}

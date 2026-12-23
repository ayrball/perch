interface SegmentsProps<T extends string> {
  label: string
  value: T | undefined
  options: readonly (readonly [T, string])[]
  onChange: (value: T) => void
  disabled?: boolean
}

/** A few choices side by side, one of them on. */
export function Segments<T extends string>({ label, value, options, onChange, disabled = false }: SegmentsProps<T>) {
  return (
    <div role="group" aria-label={label} className="segments">
      {options.map(([id, text]) => (
        <button
          key={id}
          type="button"
          aria-pressed={id === value}
          aria-disabled={disabled}
          onClick={() => !disabled && id !== value && onChange(id)}
        >
          {text}
        </button>
      ))}
    </div>
  )
}

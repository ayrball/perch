import { useId, useState, type FormEvent } from 'react'
import { parsePairingCode, type Camera } from '../lib/cameras'

export function PairForm({ onAdd }: { onAdd: (camera: Camera) => void }) {
  const id = useId()
  const [code, setCode] = useState('')
  const [invalid, setInvalid] = useState(false)

  const submit = (event: FormEvent) => {
    event.preventDefault()
    const camera = parsePairingCode(code)
    setInvalid(!camera)
    if (!camera) return
    setCode('')
    onAdd(camera)
  }

  return (
    <form className="pair-form" onSubmit={submit}>
      <label htmlFor={id}>Paste the code from your camera phone</label>
      <p className="muted" id={`${id}-hint`}>
        On the camera phone, open Add a viewer and tap Copy code.
      </p>
      <textarea
        id={id}
        rows={4}
        value={code}
        onChange={event => {
          setCode(event.target.value)
          setInvalid(false)
        }}
        aria-describedby={`${id}-hint`}
        aria-invalid={invalid}
        autoComplete="off"
        autoCapitalize="off"
        spellCheck={false}
      />
      {invalid && (
        <p role="alert" className="error">
          This code is not complete. Copy it again on the camera phone.
        </p>
      )}
      <button type="submit" className="button primary">
        Add camera
      </button>
    </form>
  )
}

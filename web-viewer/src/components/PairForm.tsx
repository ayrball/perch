import { useId, useState, type FormEvent } from 'react'
import { publicMode, sameService } from '../lib/account'
import { homeAllowed } from '../lib/cameraLink'
import { parsePairingCode, type Camera } from '../lib/cameras'

const NOT_COMPLETE = 'This code is not complete. Copy it again on the camera phone.'
const ONLY_AT_HOME =
  'This camera only works at home. On the camera phone, open Settings, turn on Watch from anywhere, and copy the code again.'

export function PairForm({ onAdd }: { onAdd: (camera: Camera) => void }) {
  const id = useId()
  const [code, setCode] = useState('')
  const [invalid, setInvalid] = useState<string | null>(null)

  const submit = (event: FormEvent) => {
    event.preventDefault()
    const camera = parsePairingCode(code)
    const problem = !camera ? NOT_COMPLETE
      : publicMode() && !sameService(camera.service) ? 'Use a camera code for this hosted service.'
      : !camera.service && !homeAllowed() ? ONLY_AT_HOME : null
    setInvalid(problem)
    if (!camera || problem) return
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
          setInvalid(null)
        }}
        aria-describedby={`${id}-hint`}
        aria-invalid={invalid !== null}
        autoComplete="off"
        autoCapitalize="off"
        spellCheck={false}
      />
      {invalid && (
        <p role="alert" className="error">
          {invalid}
        </p>
      )}
      <button type="submit" className="button primary">
        Add camera
      </button>
    </form>
  )
}

import { useCallback, useEffect, useRef, useState } from 'react'
import { describeError, type CameraSettings, type PerchClient, type SettingsChange } from '../lib/api'

/**
 * The camera's settings. A change shows at once and is sent in order; when the camera refuses it,
 * the real value comes back. They are loaded again each time `active` turns true.
 */
export function useSettings(client: PerchClient | null, active = true) {
  const [saved, setSaved] = useState<CameraSettings | null>(null)
  const [pending, setPending] = useState<SettingsChange>({})
  const [error, setError] = useState<string | null>(null)
  const queue = useRef<Promise<void>>(Promise.resolve())
  const waiting = useRef(0)
  const clientRef = useRef(client)
  clientRef.current = client
  const wanted = client !== null && active

  const load = useCallback(async () => {
    try {
      const settings = await clientRef.current?.getSettings()
      if (settings) setSaved(settings)
      return true
    } catch (reason) {
      setError(describeError(reason))
      return false
    }
  }, [])

  useEffect(() => {
    if (wanted) void load().then(ok => ok && setError(null))
  }, [wanted, load, client])

  const save = (change: SettingsChange, onSaved?: (settings: CameraSettings) => void) => {
    if (!client) return
    const stale = () => client !== clientRef.current || client.networkSignal?.aborted
    if (stale()) return
    waiting.current++
    setPending(current => ({ ...current, ...change }))
    setError(null)
    queue.current = queue.current.then(async () => {
      try {
        if (stale()) return
        const settings = await client.changeSettings(change)
        if (stale()) return
        setSaved(settings)
        onSaved?.(settings)
      } catch (reason) {
        if (stale()) return
        // The camera may have taken the change although the answer got lost, so ask for the real values.
        await load()
        setError(`Not saved. ${reason instanceof Error && reason.message ? describeError(reason) : "The camera can't be reached."}`)
      } finally {
        if (--waiting.current === 0) setPending({})
      }
    })
  }

  return { settings: saved && { ...saved, ...pending }, error, save, retry: () => void load().then(ok => ok && setError(null)) }
}

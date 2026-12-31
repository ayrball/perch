import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { describeError, type CameraSettings, type PerchClient, type SettingsChange } from '../lib/api'

/**
 * The camera's settings. A change shows at once and is sent in order; when the camera refuses it,
 * the real value comes back. They are loaded again each time `active` turns true.
 */
export function useSettings(client: PerchClient | null, active = true) {
  const [saved, setSaved] = useState<CameraSettings | null>(null)
  const [pending, setPending] = useState<SettingsChange>({})
  const [error, setError] = useState<string | null>(null)
  const queue = useMemo(() => ({ tail: Promise.resolve(), waiting: 0 }), [client])
  const clientRef = useRef(client)
  clientRef.current = client
  const stale = useCallback(() => !client || client !== clientRef.current || client.inactive, [client])

  const load = useCallback(async () => {
    if (!client || stale()) return
    try {
      const settings = await client.getSettings()
      if (stale()) return
      setSaved(settings)
      setError(null)
    } catch (reason) {
      if (!stale()) setError(describeError(reason))
    }
  }, [client, stale])

  useEffect(() => {
    setPending({})
    setSaved(null)
    setError(null)
  }, [client])

  useEffect(() => {
    if (active) void load()
  }, [active, load])

  const save = (change: SettingsChange, onSaved?: (settings: CameraSettings) => void) => {
    if (!client || stale()) return
    queue.waiting++
    setPending(current => ({ ...current, ...change }))
    setError(null)
    queue.tail = queue.tail.then(async () => {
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
        if (stale()) return
        setError(`Not saved. ${reason instanceof Error && reason.message ? describeError(reason) : "The camera can't be reached."}`)
      } finally {
        if (--queue.waiting === 0 && !stale()) setPending({})
      }
    })
  }

  return { settings: saved && { ...saved, ...pending }, error, save, retry: load }
}

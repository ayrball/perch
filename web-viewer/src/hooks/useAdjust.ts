import { useEffect, useRef, useState } from 'react'
import type { CameraChange } from '../lib/api'
import { createLatestSender } from '../lib/latestSender'
import type { LinkedCamera } from './useCameraLinks'

export const ADJUST_GAP_MS = 200
/** The camera needs a moment, so its first answers can still have the old value. */
export const SETTLE_MS = 2500

type Adjustment = Pick<CameraChange, 'zoom' | 'exposure'>

/** Zoom and brightness: the control follows the finger, and shows the camera's own value afterwards. */
export function useAdjust(link: LinkedCamera, onError: (error: unknown) => void) {
  const [draft, setDraft] = useState<Adjustment>({})
  const sender = useRef<ReturnType<typeof createLatestSender<Adjustment>> | null>(null)
  const settle = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  const errorRef = useRef(onError)
  errorRef.current = onError

  useEffect(() => {
    const { client, applyStatus } = link
    setDraft({})
    const current = createLatestSender<Adjustment>(
      async change => {
        if (client) applyStatus(await client.adjustCamera(change))
      },
      ADJUST_GAP_MS,
      error => {
        if (error) {
          setDraft({})
          if (!client?.networkSignal?.aborted) errorRef.current(error)
        } else {
          settle.current = setTimeout(() => setDraft({}), SETTLE_MS)
        }
      },
    )
    sender.current = current
    return () => {
      current.stop()
      clearTimeout(settle.current)
    }
  }, [link.client])

  const adjust = (change: Adjustment) => {
    if (link.client?.networkSignal?.aborted) return
    clearTimeout(settle.current)
    setDraft(old => ({ ...old, ...change }))
    sender.current?.push(change)
  }

  return {
    zoom: draft.zoom ?? link.status?.zoom ?? 1,
    exposure: draft.exposure ?? link.status?.exposure ?? 0,
    /** What was recognised a moment ago is no longer at the same place in the picture. */
    zooming: draft.zoom !== undefined,
    adjust,
  }
}

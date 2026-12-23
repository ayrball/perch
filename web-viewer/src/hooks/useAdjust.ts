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
  const latest = useRef({ link, onError })
  latest.current = { link, onError }

  useEffect(() => {
    const current = createLatestSender<Adjustment>(
      async change => {
        const { client, applyStatus } = latest.current.link
        if (client) applyStatus(await client.adjustCamera(change))
      },
      ADJUST_GAP_MS,
      error => {
        if (error) {
          setDraft({})
          latest.current.onError(error)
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
  }, [])

  const adjust = (change: Adjustment) => {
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

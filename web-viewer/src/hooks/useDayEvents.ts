import { useEffect, useMemo, useRef, useState } from 'react'
import type { PerchEvent } from '../lib/api'
import { mergeEvents, type DayEvent, type DayRange } from '../lib/day'
import type { LinkedCamera } from './useCameraLinks'

export const EVENTS_POLL_MS = 10_000

interface Loaded {
  day: number
  events: PerchEvent[]
}

export interface DayEvents {
  /** The events of all cameras, newest first. Stays the same array until something was loaded. */
  events: DayEvent[]
  loading: boolean
  /** Cameras whose events for this day are missing or may be out of date. */
  missing: string[]
}

/** Loads one day from every camera. Only today is asked for again, because the past does not change. */
export function useDayEvents(links: LinkedCamera[], { from, to }: DayRange, isToday: boolean): DayEvents {
  const [loaded, setLoaded] = useState<Record<string, Loaded>>({})
  const [failed, setFailed] = useState<Record<string, boolean>>({})
  const linksRef = useRef(links)
  linksRef.current = links

  // Changes when a camera comes, goes, or answers on another address.
  const reachable = links.map(({ camera, client, whepUrl }) => `${camera.id} ${client ? whepUrl : ''} ${camera.token}`).join()

  useEffect(() => {
    const controller = new AbortController()
    const { signal } = controller
    const timers = new Set<ReturnType<typeof setTimeout>>()

    for (const { camera, client } of linksRef.current) {
      if (!client) continue
      const load = async () => {
        let again = isToday
        try {
          const events = await client.getEvents(from, to, signal)
          if (signal.aborted) return
          setLoaded(all => ({ ...all, [camera.id]: { day: from, events } }))
          setFailed(all => ({ ...all, [camera.id]: false }))
        } catch {
          if (signal.aborted) return
          setFailed(all => ({ ...all, [camera.id]: true }))
          again = true
        }
        if (!again) return
        const timer = setTimeout(() => {
          timers.delete(timer)
          void load()
        }, EVENTS_POLL_MS)
        timers.add(timer)
      }
      void load()
    }

    return () => {
      controller.abort()
      timers.forEach(clearTimeout)
    }
  }, [reachable, from, to, isToday])

  const names = links.map(({ camera }) => `${camera.id} ${camera.name}`).join('\n')
  const events = useMemo(
    () =>
      mergeEvents(
        linksRef.current.map(({ camera }) => ({
          cameraId: camera.id,
          cameraName: camera.name,
          events: loaded[camera.id]?.day === from ? loaded[camera.id].events : [],
        })),
      ),
    // `names` stands for the cameras: `links` is a new array on every status poll.
    [loaded, from, names],
  )

  const missing: string[] = []
  let loading = false
  for (const { camera, client, connection } of links) {
    const known = loaded[camera.id]?.day === from
    if (known && !isToday) continue
    if (connection === 'connecting') loading = true
    else if (!client || failed[camera.id]) missing.push(camera.name)
    else if (!known) loading = true
  }
  return { events, loading, missing }
}

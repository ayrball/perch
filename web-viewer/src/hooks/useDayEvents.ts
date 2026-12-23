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

  const loaders = useRef(new Map<string, () => void>())
  const linkKey = ({ camera, client, whepUrl }: LinkedCamera) => (client ? `${camera.id} ${whepUrl} ${camera.token}` : null)
  // Changes when a camera comes, goes, or answers on another address.
  const reachable = links.map(linkKey).join()

  // Each camera loads by itself, so one with bad Wi-Fi does not start the others over.
  useEffect(() => {
    const running = loaders.current
    const wanted = new Map<string, LinkedCamera>()
    for (const link of linksRef.current) {
      const key = linkKey(link)
      if (key) wanted.set(`${key} ${from} ${to} ${isToday}`, link)
    }
    for (const [key, stop] of running) {
      if (wanted.has(key)) continue
      stop()
      running.delete(key)
    }
    for (const [key, { camera, client }] of wanted) {
      if (!client || running.has(key)) continue
      const controller = new AbortController()
      const { signal } = controller
      let timer: ReturnType<typeof setTimeout> | undefined
      const later = () => {
        timer = setTimeout(() => (document.hidden ? later() : void load()), EVENTS_POLL_MS)
      }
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
        if (again) later()
      }
      running.set(key, () => {
        controller.abort()
        clearTimeout(timer)
      })
      void load()
    }
  }, [reachable, from, to, isToday])

  useEffect(() => {
    const running = loaders.current
    return () => {
      running.forEach(stop => stop())
      running.clear()
    }
  }, [])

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

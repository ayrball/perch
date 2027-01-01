import { useEffect, useMemo, useRef, useState } from 'react'
import type { PerchEvent } from '../lib/api'
import { pairingKey } from '../lib/cameras'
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

interface Loader {
  cameraId: string
  client: NonNullable<LinkedCamera['client']>
  stop: () => void
  reload: () => void
}

/** How often each camera had news. A higher number loads its events again at once. */
export type News = Record<string, number>

/** A camera can be paired again under the same id with different permissions. */
export function eventPairing({ camera, status, pairing }: LinkedCamera) {
  return JSON.stringify([pairingKey(camera), pairing?.id, status?.access])
}

/** Loads one day from every camera. Only today is asked for again, because the past does not change. */
export function useDayEvents(links: LinkedCamera[], { from, to }: DayRange, isToday: boolean, news: News = {}): DayEvents {
  const [loaded, setLoaded] = useState<Record<string, Loaded>>({})
  const [failed, setFailed] = useState<Record<string, boolean>>({})
  const linksRef = useRef(links)
  linksRef.current = links

  const loaders = useRef(new Map<string, Loader>())
  const linkKey = (link: LinkedCamera) => link.client ? `${eventPairing(link)} ${link.whepUrl}` : null

  // Each camera loads by itself, so one with bad Wi-Fi does not start the others over.
  useEffect(() => {
    const running = loaders.current
    const wanted = new Map<string, LinkedCamera>()
    for (const link of links) {
      const key = linkKey(link)
      if (key) wanted.set(`${key} ${from} ${to} ${isToday}`, link)
    }
    for (const [key, loader] of running) {
      if (wanted.get(key)?.client === loader.client) continue
      loader.stop()
      running.delete(key)
    }
    for (const [key, link] of wanted) {
      const { camera, client } = link
      if (!client || running.has(key)) continue
      const pairing = eventPairing(link)
      const controller = new AbortController()
      const { signal } = controller
      let timer: ReturnType<typeof setTimeout> | undefined
      let loading = false
      let stale = false
      const later = () => {
        timer = setTimeout(() => (document.hidden ? later() : void load()), EVENTS_POLL_MS)
      }
      const load = async () => {
        let again = isToday
        loading = true
        stale = false
        try {
          const events = await client.getEvents(from, to, signal)
          if (signal.aborted || client.inactive) return
          setLoaded(all => ({ ...all, [pairing]: { day: from, events } }))
          setFailed(all => ({ ...all, [pairing]: false }))
        } catch {
          if (signal.aborted || client.inactive) return
          setFailed(all => ({ ...all, [pairing]: true }))
          again = true
        }
        loading = false
        if (stale) void load()
        else if (again) later()
      }
      running.set(key, {
        cameraId: camera.id,
        client,
        stop: () => {
          controller.abort()
          clearTimeout(timer)
        },
        reload: () => {
          // An answer that is already on its way can be older than the news.
          stale = loading
          if (loading) return
          clearTimeout(timer)
          void load()
        },
      })
      void load()
    }
  }, [links, from, to, isToday])

  useEffect(() => {
    const running = loaders.current
    return () => {
      running.forEach(loader => loader.stop())
      running.clear()
    }
  }, [])

  const heard = useRef(news)
  useEffect(() => {
    const before = heard.current
    heard.current = news
    if (!isToday || document.hidden) return
    loaders.current.forEach(({ cameraId, reload }) => {
      if (news[cameraId] !== before[cameraId]) reload()
    })
  }, [news, isToday])

  const pairings = JSON.stringify(links.map(link => [eventPairing(link), link.camera.name]))
  useEffect(() => {
    const active = new Set(linksRef.current.map(eventPairing))
    function prune<T>(all: Record<string, T>) {
      const keys = Object.keys(all)
      if (keys.every(key => active.has(key))) return all
      return Object.fromEntries(Object.entries(all).filter(([key]) => active.has(key)))
    }
    setLoaded(prune<Loaded>)
    setFailed(prune<boolean>)
  }, [pairings])

  const events = useMemo(
    () =>
      mergeEvents(
        linksRef.current.map(link => {
          const data = loaded[eventPairing(link)]
          return {
            cameraId: link.camera.id,
            cameraName: link.camera.name,
            events: data?.day === from ? data.events : [],
          }
        }),
      ),
    // `links` is a new array on every status poll.
    [loaded, from, pairings],
  )

  const missing: string[] = []
  let loading = false
  for (const link of links) {
    const { camera, client, connection } = link
    const pairing = eventPairing(link)
    const known = loaded[pairing]?.day === from
    if (known && !isToday) continue
    if (connection === 'connecting') loading = true
    else if (!client || failed[pairing]) missing.push(camera.name)
    else if (!known) loading = true
  }
  return { events, loading, missing }
}

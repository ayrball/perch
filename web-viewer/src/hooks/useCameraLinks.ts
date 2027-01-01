import { useLayoutEffect, useRef, useState } from 'react'
import { isGuestCode, type Status } from '../lib/api'
import { pairingKey, type Camera } from '../lib/cameras'
import { CameraLink, LocalNetwork, type LinkState } from '../lib/cameraLink'
import { allowAttempt, forgetAttempts, publicMode } from '../lib/account'
import { stopWaiting } from '../lib/tunnel'

/** A page hidden for this long can have slept, and its waiting connection can be dead. */
const SHORT_MS = 5 * 60_000

/** A missing pairing ends the link. An intermediate address list can retire just its route. */
export type Invalidated = Map<string, readonly string[] | null>

export interface LinkedCamera extends LinkState {
  camera: Camera
  /** Available once the link starts, including while it searches or reconnects. */
  pairing?: { id: number; signal: AbortSignal }
  applyStatus: (status: Status) => void
}

/** Status is authoritative. Until a guest code connects, show only the live surface. */
export function accessOf({ camera, status }: LinkedCamera) {
  return status ? status.access : isGuestCode(camera.token) ? 'live' : undefined
}

export function canReadEvents(link: LinkedCamera) {
  return accessOf(link) !== 'live'
}

const CONNECTING: LinkState = { connection: 'connecting', status: null, client: null, whepUrl: null, tunnel: null }

/** One connection per paired camera, shared by the whole page. */
export function useCameraLinks(
  cameras: Camera[], onCamera: (camera: Camera, previous: Camera) => void, invalidated?: Invalidated,
): LinkedCamera[] {
  const links = useRef(new Map<string, CameraLink>())
  const sequence = useRef(0)
  const [network] = useState(() => new LocalNetwork())
  const [states, setStates] = useState<Record<string, Omit<LinkedCamera, 'camera'>>>({})
  const onCameraRef = useRef(onCamera)
  onCameraRef.current = onCamera

  useLayoutEffect(() => {
    const current = links.current
    const wanted = new Set(cameras.map(pairingKey))
    for (const [key, link] of current) {
      if (wanted.has(key) && invalidated?.get(key) !== null) continue
      link.stop()
      current.delete(key)
      setStates(({ [key]: _gone, ...rest }) => rest)
    }
    for (const camera of cameras) {
      const key = pairingKey(camera)
      const existing = current.get(key)
      if (existing) {
        existing.update(camera, invalidated?.get(key) ?? undefined)
        continue
      }
      let pairing: LinkedCamera['pairing']
      const publish = (state: LinkState): void => {
        // A learned service can change and revert before React sees a different map key.
        const signal = link.pairingSignal
        if (pairing?.signal !== signal) pairing = { id: ++sequence.current, signal }
        const { client } = state
        // Capture the exact client. Pairing keys can be reused after removal or a reconnect.
        const applyStatus = (status: Status) => { if (client) link.applyStatus(client, status) }
        const snapshot = { ...state, pairing, applyStatus }
        setStates(all => ({ ...all, [key]: snapshot }))
      }
      const link = new CameraLink(
        camera,
        publish,
        (updated, previous) => onCameraRef.current(updated, previous),
        network,
      )
      current.set(key, link)
      publish(CONNECTING)
      link.start()
    }
  }, [cameras, network, invalidated])

  useLayoutEffect(() => {
    const current = links.current
    let hiddenAt = 0
    const onVisibility = (event?: Event) => {
      if (document.hidden) {
        if (event) hiddenAt = Date.now()
        return
      }
      // With an account a new connection costs a ticket. After a short look elsewhere the old one still listens.
      if (!event || !publicMode() || Date.now() - hiddenAt > SHORT_MS) {
        stopWaiting()
        allowAttempt()
      }
      current.forEach(link => link.wake())
    }
    const onNetwork = (event: Event) => {
      network.change(event.type === 'online')
      forgetAttempts()
      current.forEach(link => link.networkChanged())
      if (!network.offline) onVisibility()
    }
    document.addEventListener('visibilitychange', onVisibility)
    window.addEventListener('offline', onNetwork)
    window.addEventListener('online', onNetwork)
    return () => {
      document.removeEventListener('visibilitychange', onVisibility)
      window.removeEventListener('offline', onNetwork)
      window.removeEventListener('online', onNetwork)
      current.forEach(link => link.stop())
      current.clear()
    }
  }, [network])

  return cameras.map(camera => {
    const state = states[pairingKey(camera)]
    return state && !state.client?.inactive ? { ...state, camera } : { ...CONNECTING, camera, pairing: state?.pairing, applyStatus: () => {} }
  })
}

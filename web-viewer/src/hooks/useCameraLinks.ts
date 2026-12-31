import { useCallback, useEffect, useRef, useState } from 'react'
import { isGuestCode, type Status } from '../lib/api'
import type { Camera } from '../lib/cameras'
import { CameraLink, LocalNetwork, type LinkState } from '../lib/cameraLink'
import { stopWaiting } from '../lib/tunnel'

export interface LinkedCamera extends LinkState {
  camera: Camera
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

/** A new code or port needs a new connection; a new name or address list does not. */
const linkKey = ({ id, port, token }: Camera) => `${id} ${port} ${token}`

/** One connection per paired camera, shared by the whole page. */
export function useCameraLinks(cameras: Camera[], onCamera: (camera: Camera) => void): LinkedCamera[] {
  const links = useRef(new Map<string, CameraLink>())
  const [network] = useState(() => new LocalNetwork())
  const [states, setStates] = useState<Record<string, LinkState>>({})
  const onCameraRef = useRef(onCamera)
  onCameraRef.current = onCamera

  useEffect(() => {
    const current = links.current
    const wanted = new Set(cameras.map(linkKey))
    for (const [key, link] of current) {
      if (wanted.has(key)) continue
      link.stop()
      current.delete(key)
      setStates(({ [key]: _gone, ...rest }) => rest)
    }
    for (const camera of cameras) {
      const key = linkKey(camera)
      const existing = current.get(key)
      if (existing) {
        existing.update(camera)
        continue
      }
      const link = new CameraLink(
        camera,
        state => setStates(all => ({ ...all, [key]: state })),
        updated => onCameraRef.current(updated),
        network,
      )
      current.set(key, link)
      link.start()
    }
  }, [cameras, network])

  useEffect(() => {
    const current = links.current
    const onVisibility = () => {
      if (document.hidden) return
      stopWaiting()
      current.forEach(link => link.wake())
    }
    const onNetwork = (event: Event) => {
      network.change(event.type === 'online')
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

  const applyStatus = useCallback((key: string, status: Status) => links.current.get(key)?.applyStatus(status), [])

  return cameras.map(camera => {
    const key = linkKey(camera)
    return { ...(states[key] ?? CONNECTING), camera, applyStatus: status => applyStatus(key, status) }
  })
}

import { useCallback, useEffect, useRef, useState } from 'react'
import type { Status } from '../lib/api'
import type { Camera } from '../lib/cameras'
import { CameraLink, type LinkState } from '../lib/cameraLink'
import { CAMERA_BACK, stopWaiting } from '../lib/tunnel'

export interface LinkedCamera extends LinkState {
  camera: Camera
  applyStatus: (status: Status) => void
}

const CONNECTING: LinkState = { connection: 'connecting', status: null, client: null, whepUrl: null, tunnel: null }

/** A new code or port needs a new connection; a new name or address list does not. */
const linkKey = ({ id, port, token }: Camera) => `${id} ${port} ${token}`

/** One connection per paired camera, shared by the whole page. */
export function useCameraLinks(cameras: Camera[], onCamera: (camera: Camera) => void): LinkedCamera[] {
  const links = useRef(new Map<string, CameraLink>())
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
      )
      current.set(key, link)
      link.start()
    }
  }, [cameras])

  useEffect(() => {
    const current = links.current
    const onVisibility = () => {
      if (document.hidden) return
      stopWaiting()
      current.forEach(link => link.wake())
    }
    const onCameraBack = () => {
      if (!document.hidden) current.forEach(link => link.wake())
    }
    document.addEventListener('visibilitychange', onVisibility)
    window.addEventListener(CAMERA_BACK, onCameraBack)
    window.addEventListener('online', onVisibility)
    return () => {
      document.removeEventListener('visibilitychange', onVisibility)
      window.removeEventListener('online', onVisibility)
      window.removeEventListener(CAMERA_BACK, onCameraBack)
      current.forEach(link => link.stop())
      current.clear()
    }
  }, [])

  const applyStatus = useCallback((key: string, status: Status) => links.current.get(key)?.applyStatus(status), [])

  return cameras.map(camera => {
    const key = linkKey(camera)
    return { ...(states[key] ?? CONNECTING), camera, applyStatus: status => applyStatus(key, status) }
  })
}

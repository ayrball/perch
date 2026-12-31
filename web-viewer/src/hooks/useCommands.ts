import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { describeError, type PerchClient, type Status } from '../lib/api'
import type { LinkedCamera } from './useCameraLinks'

export interface Notice {
  text: string
  failed: boolean
}

export const NOTICE_MS = 5000

/** Commands to one camera. The page shows the result at once and takes it back when it fails. */
export function useCommands(link: LinkedCamera) {
  const [notice, setNotice] = useState<Notice | null>(null)
  const running = useMemo(() => new Set<string>(), [link.client])
  const latest = useRef(link)
  latest.current = link

  const say = useCallback((text: string, failed = false) => setNotice({ text, failed }), [])
  const fail = useCallback((error: unknown) => say(describeError(error), true), [say])

  useEffect(() => {
    if (!notice || notice.failed) return
    const timer = setTimeout(() => setNotice(null), NOTICE_MS)
    return () => clearTimeout(timer)
  }, [notice])

  /** `expected` is the part of the status that will change. Two presses of one button count once. */
  const run = async (
    name: string,
    command: (client: PerchClient) => Promise<Status | void>,
    { expected = {}, done }: { expected?: Partial<Status>; done?: string } = {},
  ) => {
    const { client, status, applyStatus } = latest.current
    if (!client || !status || link.client !== client || client.inactive || running.has(name)) return
    running.add(name)
    setNotice(null)
    const before = Object.fromEntries(Object.keys(expected).map(key => [key, status[key as keyof Status]]))
    if (Object.keys(expected).length > 0) applyStatus({ ...status, ...expected })
    try {
      const answer = await command(client)
      if (client.inactive || latest.current.client !== client) return
      if (answer) applyStatus(answer)
      if (done) say(done)
    } catch (error) {
      if (client.inactive || latest.current.client !== client) return
      const now = latest.current
      if (now.status && Object.keys(before).length > 0) applyStatus({ ...now.status, ...before })
      fail(error)
    } finally {
      running.delete(name)
    }
  }

  return { run, notice, say, fail }
}

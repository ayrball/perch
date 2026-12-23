import { useEffect, useState } from 'react'

/** A short look at another tab must not interrupt the live video. */
export const HIDDEN_GRACE_MS = 30_000

/** False while the page has been in the background for a while: nobody is watching. */
export function usePageInUse(): boolean {
  const [inUse, setInUse] = useState(true)

  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | undefined
    const check = () => {
      clearTimeout(timer)
      if (document.hidden) timer = setTimeout(() => setInUse(false), HIDDEN_GRACE_MS)
      else setInUse(true)
    }
    check()
    document.addEventListener('visibilitychange', check)
    return () => {
      clearTimeout(timer)
      document.removeEventListener('visibilitychange', check)
    }
  }, [])

  return inUse
}

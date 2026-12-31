import { useCallback, useEffect, useState } from 'react'
import { describeError, type PerchClient, type StoredMessage } from '../lib/api'

/** What this camera can say. Null until it answered. */
export function useMessages(client: PerchClient | null) {
  const [messages, setMessages] = useState<StoredMessage[] | null>(null)
  const [error, setError] = useState<string | null>(null)

  const reload = useCallback(async () => {
    if (!client || client.inactive) return
    try {
      const list = await client.getMessages()
      if (client.inactive) return
      setMessages(list)
      setError(null)
    } catch (reason) {
      if (!client.inactive) setError(describeError(reason))
    }
  }, [client])

  useEffect(() => {
    setMessages(null)
    setError(null)
    void reload()
  }, [reload])

  return { messages, error, reload }
}

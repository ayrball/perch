import { useCallback, useEffect, useState } from 'react'
import { describeError, type PerchClient, type StoredMessage } from '../lib/api'

/** What this camera can say. Null until it answered. */
export function useMessages(client: PerchClient | null) {
  const [messages, setMessages] = useState<StoredMessage[] | null>(null)
  const [error, setError] = useState<string | null>(null)

  const reload = useCallback(async () => {
    if (!client) return
    try {
      setMessages(await client.getMessages())
      setError(null)
    } catch (reason) {
      setError(describeError(reason))
    }
  }, [client])

  useEffect(() => void reload(), [reload])

  return { messages, error, reload }
}

/**
 * Sends a value that changes quickly, such as a slider: at once, then at most once per `gapMs`,
 * never two at a time, and always the last value. Changes that wait are merged.
 */
export function createLatestSender<T extends object>(
  send: (change: T) => Promise<unknown>,
  gapMs: number,
  /** Everything was sent, or a change failed and the waiting ones were dropped. */
  onSettled: (error: unknown) => void,
) {
  let waiting: T | null = null
  let running = false
  let stopped = false

  const run = async () => {
    running = true
    let failure: unknown = null
    while (waiting && !stopped) {
      const change = waiting
      waiting = null
      const gap = new Promise(resolve => setTimeout(resolve, gapMs))
      try {
        await send(change)
      } catch (error) {
        failure = error
        waiting = null
        break
      }
      await gap
    }
    running = false
    if (!stopped) onSettled(failure)
  }

  return {
    push(change: T) {
      waiting = { ...waiting, ...change }
      if (!running) void run()
    },
    stop() {
      stopped = true
    },
  }
}

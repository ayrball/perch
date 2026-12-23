/** Runs at most `max` tasks at once. A task whose signal aborts while it waits never starts. */
export function createLimiter(max: number) {
  let running = 0
  const waiting: (() => void)[] = []

  const next = () => {
    if (running < max) waiting.shift()?.()
  }

  return function run<T>(task: () => Promise<T>, signal: AbortSignal): Promise<T> {
    return new Promise<T>((resolve, reject) => {
      const start = () => {
        signal.removeEventListener('abort', cancel)
        running++
        task()
          .then(resolve, reject)
          .finally(() => {
            running--
            next()
          })
      }
      const cancel = () => {
        const index = waiting.indexOf(start)
        if (index >= 0) waiting.splice(index, 1)
        reject(new DOMException('Aborted', 'AbortError'))
      }
      if (signal.aborted) return cancel()
      signal.addEventListener('abort', cancel, { once: true })
      waiting.push(start)
      next()
    })
  }
}

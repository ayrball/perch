import { afterEach, vi } from 'vitest'

// jsdom does not implement media playback; the player only needs the calls to be harmless.
Object.defineProperty(HTMLMediaElement.prototype, 'play', {
  configurable: true,
  value: vi.fn(() => Promise.resolve())
})
Object.defineProperty(HTMLMediaElement.prototype, 'pause', {
  configurable: true,
  value: vi.fn()
})

// Not a stubGlobal on purpose: it must survive vi.unstubAllGlobals() between tests.
Object.defineProperty(globalThis, 'ResizeObserver', {
  configurable: true,
  writable: true,
  value: class {
    observe() {}
    disconnect() {}
  }
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  localStorage.clear()
  window.history.replaceState(null, '', '/')
  delete document.documentElement.dataset.look
})

import { describe, it, expect, vi, beforeEach } from 'vitest'
import { createNotifications, isWanted, loadAlerts, saveAlerts } from '../lib/alerts'
import { createLatestSender } from '../lib/latestSender'
import { clipMinutes, describeSpace } from '../lib/recording'
import { pointIn, videoRect } from '../lib/videoRect'
import { makeEvent } from '../test-utils/fixtures'

describe('the picture inside the video element', () => {
  it('leaves out the black edges', () => {
    expect(videoRect(1000, 1000, 1600, 900)).toEqual({ left: 0, top: 218.75, width: 1000, height: 562.5 })
    expect(videoRect(1600, 900, 900, 1600)).toEqual({ left: 546.875, top: 0, width: 506.25, height: 900 })
    expect(videoRect(800, 450, 1600, 900)).toEqual({ left: 0, top: 0, width: 800, height: 450 })
  })

  it('is nowhere before the video has a size', () => {
    expect(videoRect(800, 450, 0, 0)).toBeNull()
    expect(videoRect(0, 0, 1600, 900)).toBeNull()
  })

  it('turns a point on the page into fractions', () => {
    const picture = { left: 100, top: 50, width: 800, height: 400 }
    expect(pointIn(picture, 500, 150)).toEqual({ x: 0.5, y: 0.25 })
    expect(pointIn(picture, 0, 1000)).toEqual({ x: 0, y: 1 })
  })
})

describe('createLatestSender', () => {
  beforeEach(() => void vi.useFakeTimers())

  it('sends at once, then the latest value once per gap', async () => {
    const send = vi.fn(async (_change: { zoom: number }) => {})
    const settled = vi.fn()
    const sender = createLatestSender(send, 200, settled)
    for (let zoom = 1; zoom <= 10; zoom++) {
      sender.push({ zoom })
      await vi.advanceTimersByTimeAsync(50)
    }
    await vi.advanceTimersByTimeAsync(400)
    expect(send.mock.calls.map(([change]) => change.zoom)).toEqual([1, 4, 8, 10])
    expect(settled).toHaveBeenCalledTimes(1)
    expect(settled).toHaveBeenCalledWith(null)
  })

  it('never has two requests on their way, and merges what waits', async () => {
    let answer = () => {}
    const send = vi.fn((_change: { zoom?: number; exposure?: number }) => new Promise<void>(resolve => (answer = resolve)))
    const sender = createLatestSender(send, 200, () => {})
    sender.push({ zoom: 1 })
    sender.push({ zoom: 2 })
    sender.push({ exposure: 3 })
    await vi.advanceTimersByTimeAsync(1000)
    expect(send).toHaveBeenCalledTimes(1)
    answer()
    await vi.advanceTimersByTimeAsync(0)
    expect(send).toHaveBeenLastCalledWith({ zoom: 2, exposure: 3 })
  })

  it('drops what waits after a failure, and works again', async () => {
    const failure = new Error('no')
    const send = vi.fn(async (_change: { zoom: number }) => {}).mockRejectedValueOnce(failure)
    const settled = vi.fn()
    const sender = createLatestSender(send, 200, settled)
    sender.push({ zoom: 1 })
    sender.push({ zoom: 2 })
    await vi.advanceTimersByTimeAsync(500)
    expect(send).toHaveBeenCalledTimes(1)
    expect(settled).toHaveBeenCalledWith(failure)
    sender.push({ zoom: 3 })
    expect(send).toHaveBeenLastCalledWith({ zoom: 3 })
  })
})

describe('space for clips', () => {
  it('uses the bitrates of the camera', () => {
    expect(clipMinutes('4K', 10)).toBe(67)
    expect(describeSpace('4K', 10)).toBe('4K fills 10 GB in about 67 minutes of clips.')
    expect(describeSpace('720p', 10)).toBe('720p fills 10 GB in about 7 hours of clips.')
  })
})

describe('alerts', () => {
  it('are for new visits only', () => {
    const wanted = (type: Parameters<typeof makeEvent>[0], choice: 'all' | 'people' | 'off') => isWanted(makeEvent(type), choice)
    expect(wanted({ type: 'PERSON' }, 'people')).toBe(true)
    expect(wanted({ type: 'MESSAGE' }, 'people')).toBe(true)
    expect(wanted({ type: 'MOTION' }, 'people')).toBe(false)
    expect(wanted({ type: 'SYSTEM' }, 'people')).toBe(true)
    expect(wanted({ type: 'MOTION' }, 'all')).toBe(true)
    expect(wanted({ type: 'PERSON', ongoing: true }, 'all')).toBe(false)
    expect(wanted({ type: 'GREETING' }, 'all')).toBe(false)
    expect(wanted({ type: 'PERSON' }, 'off')).toBe(false)
  })

  it('remember the choice, and forget notifications that are not allowed any more', () => {
    expect(loadAlerts()).toEqual({ choice: 'people', system: false })
    saveAlerts({ choice: 'all', system: true })
    expect(loadAlerts()).toEqual({ choice: 'all', system: false })
    vi.stubGlobal('isSecureContext', true)
    vi.stubGlobal('Notification', { permission: 'granted' })
    expect(loadAlerts()).toEqual({ choice: 'all', system: true })
    localStorage.setItem('perch.viewer.alerts', '{broken')
    expect(loadAlerts().choice).toBe('people')
  })

  it('survive a browser that refuses to show a notification', () => {
    vi.stubGlobal(
      'Notification',
      class {
        static permission = 'granted'
        constructor() {
          throw new TypeError('Illegal constructor')
        }
      }
    )
    expect(createNotifications().notify('Person', '10:00', 'a', new AbortController().signal, () => {})).toBe(false)
  })
})

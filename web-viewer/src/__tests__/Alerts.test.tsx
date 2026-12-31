import { describe, it, expect, vi, beforeEach } from 'vitest'
import { act, fireEvent, render, renderHook, screen } from '@testing-library/react'
import { App } from '../App'
import * as accounts from '../components/AccountGate'
import { TOAST_MS } from '../components/Toasts'
import { useAlerts } from '../hooks/useAlerts'
import { STEADY_MS } from '../hooks/useEventStreams'
import { HIDDEN_GRACE_MS } from '../hooks/usePageInUse'
import type { PerchEvent } from '../lib/api'
import { ALERTS_KEY, createNotifications, loadAlerts, saveAlerts } from '../lib/alerts'
import * as keys from '../lib/awayKeys'
import { STATUS_POLL_MS } from '../lib/cameraLink'
import { saveCameras, saveMode, STORAGE_KEY } from '../lib/cameras'
import { FakePeerConnection, installFakeRtc } from '../test-utils/fakeRtc'
import { jsonResponse, makeCamera, makeEvent, makeStatus } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone, trackObjectUrls, type FakePhone } from '../test-utils/network'

const HOST = '10.0.0.1:8080'
const NOW = new Date('2026-12-22T15:00:00').getTime()
const wait = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const toasts = () => screen.queryAllByTestId('toast')
const count = (path: string) => network.requests().filter(request => request === `GET ${HOST}${path}`).length

let phone: FakePhone
let network: ReturnType<typeof fakeNetwork>
let hidden: boolean

async function setHidden(value: boolean) {
  hidden = value
  fireEvent(document, new Event('visibilitychange'))
  await wait()
}

async function announce(overrides: Partial<PerchEvent>) {
  const event = makeEvent({ id: 7, type: 'PERSON', people: 1, timestamp: Date.now(), ...overrides })
  phone.events = [event, ...phone.events]
  phone.announce(event)
  await wait()
}

async function open(mode: 'wall' | 'day' = 'wall') {
  saveMode(mode)
  const view = render(<App />)
  await wait()
  await wait()
  return view
}

beforeEach(() => {
  vi.useFakeTimers()
  vi.setSystemTime(NOW)
  installFakeRtc()
  trackObjectUrls()
  hidden = false
  vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden)
  phone = fakePhone({ status: makeStatus({ hosts: ['10.0.0.1'] }) })
  network = fakeNetwork({ [HOST]: phone })
  vi.stubGlobal('fetch', network)
  saveCameras([makeCamera({ hosts: ['10.0.0.1'] })])
})

describe('the event stream', () => {
  it('is one per camera and brings new events into the day at once', async () => {
    await open('day')
    expect(phone.streams.size).toBe(1)
    expect(count('/api/events')).toBe(1)
    await announce({ type: 'MOTION' })
    expect(screen.getByRole('listitem').textContent).toContain('Motion')
    expect(count('/api/events')).toBe(2)
  })

  it('connects again with a growing pause, and then looks for missed events', async () => {
    await open('day')
    act(() => phone.dropStreams())
    await wait(999)
    expect(count('/api/events/stream')).toBe(1)
    await wait(1)
    expect(count('/api/events/stream')).toBe(2)
    expect(count('/api/events')).toBe(2)
    act(() => phone.dropStreams())
    await wait(1000)
    expect(count('/api/events/stream')).toBe(2)
    await wait(1000)
    expect(count('/api/events/stream')).toBe(3)
    await wait(STEADY_MS + 1)
    act(() => phone.dropStreams())
    await wait(1000)
    expect(count('/api/events/stream')).toBe(4)
  })

  it('leaves an older camera app without it alone', async () => {
    const answer = network.getMockImplementation()!
    network.mockImplementation(async (url, init) =>
      url.endsWith('/stream') ? jsonResponse({ error: 'Not found' }, 404) : answer(url, init)
    )
    await open('day')
    await wait(60_000)
    expect(count('/api/events/stream')).toBe(1)
  })

  it('ends in a hidden tab, and with the page', async () => {
    const { unmount } = await open()
    await setHidden(true)
    await wait(HIDDEN_GRACE_MS)
    expect(phone.streams.size).toBe(0)
    await setHidden(false)
    expect(phone.streams.size).toBe(1)
    unmount()
    expect(phone.streams.size).toBe(0)
  })
})

describe('alerts', () => {
  it('show who came, and open the live view', async () => {
    await open()
    await announce({ people: 2 })
    expect(toasts()[0].textContent).toMatch(/2 people.*Front door.*3:00/)
    fireEvent.click(toasts()[0].querySelector('button')!)
    await wait()
    expect(screen.getByRole('button', { name: 'Back' })).toBeDefined()
    expect(toasts()).toHaveLength(0)
  })

  it('are quiet about the rest of a visit, greetings, and motion unless it is wanted', async () => {
    await open()
    await announce({ ongoing: true })
    await announce({ id: 8, type: 'GREETING' })
    await announce({ id: 9, type: 'MOTION' })
    expect(toasts()).toHaveLength(0)
  })

  it('show motion after choosing everything, and nothing when off', async () => {
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }))
    await wait()
    const choice = screen.getByLabelText('While this page is open')
    // No https here, so nothing is offered that can't work.
    expect(screen.queryByText('Also when the page is in the background')).toBeNull()
    fireEvent.change(choice, { target: { value: 'all' } })
    await announce({ type: 'MOTION' })
    expect(toasts()).toHaveLength(1)
    fireEvent.change(choice, { target: { value: 'off' } })
    expect(toasts()).toHaveLength(0)
    await announce({ id: 8 })
    expect(toasts()).toHaveLength(0)
  })

  it('go away by themselves, but not under the mouse, and are at most three', async () => {
    await open()
    for (let id = 1; id <= 5; id++) await announce({ id })
    expect(toasts()).toHaveLength(3)
    fireEvent.pointerEnter(toasts()[0])
    await wait(TOAST_MS)
    expect(toasts()).toHaveLength(1)
    fireEvent.pointerLeave(toasts()[0])
    await wait(TOAST_MS)
    expect(toasts()).toHaveLength(0)
  })

  it('say nothing about a person you are already watching', async () => {
    await open()
    fireEvent.click(screen.getByRole('button', { name: /^Open Front door/ }))
    await announce({})
    expect(toasts()).toHaveLength(0)
  })

  it('open the clip when the event is a while ago', async () => {
    await open()
    await announce({ clipState: 'none' })
    fireEvent.pointerEnter(toasts()[0])
    await wait(61_000)
    fireEvent.click(toasts()[0].querySelector('button')!)
    expect(screen.queryByRole('dialog')).toBeNull()
    await wait()
    expect(screen.getByRole('dialog', { name: 'Person, Front door' })).toBeDefined()
  })
})

describe('notifications of the system', () => {
  const shown: FakeNotification[] = []
  class FakeNotification {
    static permission = 'granted'
    static requestPermission = vi.fn(async () => FakeNotification.permission)
    static fail = false
    onclick: (() => void) | null = null
    onclose: (() => void) | null = null
    onerror: (() => void) | null = null
    close = vi.fn()
    constructor(readonly title: string) {
      if (FakeNotification.fail) throw new TypeError('Illegal constructor')
      shown.push(this)
    }
  }

  beforeEach(() => {
    shown.length = 0
    FakeNotification.permission = 'granted'
    FakeNotification.fail = false
    FakeNotification.requestPermission.mockReset()
    vi.spyOn(window, 'focus').mockImplementation(() => {})
    vi.stubGlobal('isSecureContext', true)
    vi.stubGlobal('Notification', FakeNotification)
  })

  function expectRetired(notice: FakeNotification, lateClick: () => void) {
    expect(notice.close).toHaveBeenCalledTimes(1)
    expect(notice.onclick).toBeNull()
    expect(notice.onclose).toBeNull()
    expect(notice.onerror).toBeNull()
    act(lateClick)
    expect(window.focus).not.toHaveBeenCalled()
    expect(screen.queryByRole('button', { name: 'Back' })).toBeNull()
  }

  async function openSettings() {
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }))
    await wait()
    return screen.getByRole<HTMLInputElement>('switch', { name: 'Also when the page is in the background' })
  }

  it('keep the event stream of a hidden tab, but give the live place back', async () => {
    saveAlerts({ choice: 'people', system: true })
    await open()
    await setHidden(true)
    await wait(HIDDEN_GRACE_MS)
    expect(FakePeerConnection.instances.filter(pc => !pc.closed)).toHaveLength(0)
    expect(phone.streams.size).toBe(1)
    await announce({})
    expect(shown.map(({ title }) => title)).toEqual(['Person, Front door'])
    act(() => shown[0].onclick!())
    await setHidden(false)
    expect(screen.getByRole('button', { name: 'Back' })).toBeDefined()
  })

  it.each([false, true])('keeps a notification through reconnect only within the same pairing, removed: %s', async removed => {
    saveAlerts({ choice: 'people', system: true })
    await open()
    await setHidden(true)
    await announce({})
    const click = shown[0].onclick!
    // The wake-up poll fails identity. The next search immediately finds the original camera.
    network.mockResolvedValueOnce(jsonResponse(makeStatus({ cameraId: 'different' })))
    await setHidden(false)
    await wait()
    expect(count('/api/events/stream')).toBe(2)
    expect(toasts()).toHaveLength(1)
    expect(shown[0].close).not.toHaveBeenCalled()
    if (removed) {
      const oldValue = localStorage.getItem(STORAGE_KEY)
      act(() => { window.dispatchEvent(new StorageEvent('storage', { key: STORAGE_KEY, oldValue, newValue: '[]' })) })
      await wait()
      expect(toasts()).toHaveLength(0)
      expectRetired(shown[0], click)
    } else {
      act(click)
      expect(screen.getByRole('button', { name: 'Back' })).toBeDefined()
    }
  })

  it('opens only new notifications when storage restores service A before React renders learned service B', async () => {
    vi.spyOn(keys, 'canSeal').mockReturnValue(false)
    const service = 'https://a.example'
    phone.status = { ...phone.status, service }
    const original = makeCamera({ hosts: phone.status.hosts, service })
    saveCameras([original])
    saveAlerts({ choice: 'people', system: true })
    await open()
    await setHidden(true)
    await announce({ id: 7 })
    const lateClick = shown[0].onclick!
    const newValue = localStorage.getItem(STORAGE_KEY)
    network.mockResolvedValueOnce(jsonResponse({ ...phone.status, service: 'https://b.example' }))
    // Keep both changes in one React batch. The mounted link learns B, but the map key stays A.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(STATUS_POLL_MS)
      const oldValue = localStorage.getItem(STORAGE_KEY)
      expect(oldValue).toContain('https://b.example')
      saveCameras([original])
      window.dispatchEvent(new StorageEvent('storage', { key: STORAGE_KEY, oldValue, newValue }))
    })
    await wait()
    await wait()
    expect(count('/api/events/stream')).toBe(2)
    await announce({ id: 8 })
    expect(shown).toHaveLength(2)
    expect(toasts()).toHaveLength(1)
    expectRetired(shown[0], lateClick)
    act(() => shown[1].onclick!())
    expect(screen.getByRole('button', { name: 'Back' })).toBeDefined()
  })

  it('clears the previous account and the unmounted viewer even with identical pairings', async () => {
    const account = vi.spyOn(accounts, 'useAccount')
    const select = (id: string) => account.mockReturnValue({ id, logout: vi.fn() })
    for (const id of ['one', 'two']) saveCameras([makeCamera({ hosts: phone.status.hosts })], STORAGE_KEY + '.' + id)
    saveAlerts({ choice: 'people', system: true })
    select('one')
    const view = await open()
    await setHidden(true)
    await announce({})
    const first = shown[0].onclick!
    select('two')
    view.rerender(<App />)
    await wait()
    await wait()
    await announce({})
    const second = shown[1].onclick!
    expectRetired(shown[0], first)
    expect(toasts()).toHaveLength(1)
    expect(shown[1].close).not.toHaveBeenCalled()
    view.unmount()
    expectRetired(shown[1], second)
  })

  it('only closes the original pairing, even when one close throws', () => {
    const viewer = createNotifications()
    const front = new AbortController()
    const back = new AbortController()
    const open = vi.fn()
    viewer.notify('Front', '', 'front:1', front.signal, open)
    viewer.notify('Front', '', 'front:2', front.signal, open)
    viewer.notify('Back', '', 'back:1', back.signal, open)
    const lateClick = shown[0].onclick!
    shown[0].close.mockImplementation(() => { throw new Error('close failed') })
    front.abort()
    expectRetired(shown[0], lateClick)
    expect(shown[1].close).toHaveBeenCalledTimes(1)
    expect(shown[2].close).not.toHaveBeenCalled()
    expect(open).not.toHaveBeenCalled()
    shown[2].onclick!()
    expect(open).toHaveBeenCalledTimes(1)
  })

  it('ignores queued clicks and closes for a replaced tag and a dismissed notification', () => {
    const viewer = createNotifications()
    const { signal } = new AbortController()
    const open = vi.fn()
    viewer.notify('First', '', 'same', signal, open)
    const click = shown[0].onclick!
    const dismiss = shown[0].onclose!
    viewer.notify('Second', '', 'same', signal, open)
    dismiss()
    expectRetired(shown[0], click)
    expect(shown[1].close).not.toHaveBeenCalled()
    const second = shown[1].onclick!
    shown[1].onclose!()
    expect(shown[1].onclick).toBeNull()
    second()
    viewer.clear()
    expect(shown[1].close).not.toHaveBeenCalled()
    expect(open).not.toHaveBeenCalled()
    expect(window.focus).not.toHaveBeenCalled()
  })

  it('keeps the newest eight notices per viewer and releases each abort listener', () => {
    const viewer = createNotifications()
    const other = createNotifications()
    const { signal } = new AbortController()
    const remove = vi.spyOn(signal, 'removeEventListener')
    const open = vi.fn()
    other.notify('Other', '', '0', signal, open)
    viewer.notify('First', '', '0', signal, open)
    const lateClick = shown[1].onclick!
    for (let id = 1; id <= 8; id++) viewer.notify('Next', '', String(id), signal, open)
    expectRetired(shown[1], lateClick)
    expect(open).not.toHaveBeenCalled()
    expect(shown.slice(2).every(n => n.onclick !== null)).toBe(true)
    viewer.clear()
    expect(remove).toHaveBeenCalledTimes(9)
    expect(shown[0].close).not.toHaveBeenCalled()
    other.clear()
    for (const notice of shown) expect(notice.close).toHaveBeenCalledTimes(1)
  })

  it.each(['disable', 'all', 'off'])('closes old notices on a settings change: %s', async change => {
    saveAlerts({ choice: 'people', system: true })
    await open()
    await setHidden(true)
    await announce({})
    const click = shown[0].onclick!
    await setHidden(false)
    const toggle = await openSettings()
    if (change === 'disable') fireEvent.click(toggle)
    else fireEvent.change(screen.getByLabelText('While this page is open'), { target: { value: change } })
    expectRetired(shown[0], click)
    expect(screen.getByRole('dialog', { name: 'Settings' })).toBeDefined()
    expect(toasts()).toHaveLength(change === 'off' ? 0 : 1)
    await setHidden(true)
    await announce({ id: 8 })
    expect(shown).toHaveLength(change === 'all' ? 2 : 1)
    expect(toasts()).toHaveLength(change === 'off' ? 0 : 2)
  })

  it.each(['constructor', 'permission'])('only disables this viewer after a %s failure', async failure => {
    saveAlerts({ choice: 'all', system: true })
    await open()
    await setHidden(true)
    await announce({})
    const click = shown[0].onclick!
    const write = vi.spyOn(Storage.prototype, 'setItem')
    if (failure === 'constructor') FakeNotification.fail = true
    else FakeNotification.permission = 'denied'
    await announce({ id: 8, type: 'MOTION' })
    expectRetired(shown[0], click)
    expect(shown).toHaveLength(1)
    expect(toasts()).toHaveLength(2)
    FakeNotification.fail = false
    FakeNotification.permission = 'granted'
    await announce({ id: 9 })
    expect(shown).toHaveLength(1)
    expect(toasts()).toHaveLength(3)
    expect(write.mock.calls.some(([key]) => key === ALERTS_KEY)).toBe(false)
    expect(loadAlerts()).toEqual({ choice: 'all', system: true })

    const other = renderHook(() => useAlerts(vi.fn()))
    announceMotion(other.result.current)
    expect(shown).toHaveLength(2)
    await setHidden(false)
    const toggle = await openSettings()
    expect(toggle.checked).toBe(false)
    fireEvent.change(screen.getByLabelText('While this page is open'), { target: { value: 'people' } })
    expect(loadAlerts()).toEqual({ choice: 'people', system: true })
    expect(toggle.checked).toBe(false)
    fireEvent.click(toggle)
    await wait()
    expect(toggle.checked).toBe(true)
    await setHidden(true)
    await announce({ id: 10 })
    expect(shown).toHaveLength(3)
  })

  it('detaches a failed notification after an asynchronous error and keeps the page alert usable', async () => {
    saveAlerts({ choice: 'people', system: true })
    await open()
    await setHidden(true)
    await announce({})
    const click = shown[0].onclick!
    const error = shown[0].onerror!
    await act(async () => { await Promise.resolve().then(error) })
    expect(shown[0].onclick).toBeNull()
    expect(shown[0].onerror).toBeNull()
    expect(shown[0].onclose).toBeNull()
    act(click)
    expect(window.focus).not.toHaveBeenCalled()
    expect(toasts()).toHaveLength(1)
    await setHidden(false)
    fireEvent.click(toasts()[0].querySelector('button')!)
    expect(screen.getByRole('button', { name: 'Back' })).toBeDefined()
  })

  function announceMotion(viewer: ReturnType<typeof useAlerts>, id = 1) {
    hidden = true
    const signal = new AbortController().signal
    act(() => viewer.announce({
      key: `front:${id}`, cameraId: 'front', cameraName: 'Front', signal, event: makeEvent({ id }),
    }, false))
  }

  it.each(['filter', 'disable', 'off', 'remove', 'clear'])('applies changes from another tab without writing back: %s', change => {
    saveAlerts({ choice: 'all', system: true })
    const { result } = renderHook(() => useAlerts(vi.fn()))
    announceMotion(result.current)
    const click = shown[0].onclick!
    const oldValue = localStorage.getItem(ALERTS_KEY)
    const other = renderHook(() => useAlerts(vi.fn()))
    if (change === 'clear') localStorage.clear()
    else if (change === 'remove') localStorage.removeItem(ALERTS_KEY)
    else if (change === 'disable') act(() => other.result.current.change({ system: false }))
    else act(() => other.result.current.change({ choice: change === 'filter' ? 'people' : 'off' }))
    const write = vi.spyOn(Storage.prototype, 'setItem')
    const key = change === 'clear' ? null : ALERTS_KEY
    const newValue = localStorage.getItem(ALERTS_KEY)
    fireEvent(window, new StorageEvent('storage', { key, oldValue, newValue }))
    expect(shown[0].onclick).toBeNull()
    expect(result.current.settings).toEqual(loadAlerts())
    expectRetired(shown[0], click)
    expect(result.current.toasts).toHaveLength(change === 'off' ? 0 : 1)
    expect(write).not.toHaveBeenCalled()
  })

  it('keeps a fresh notice when both All → Off → All events arrive after it', () => {
    const all = { choice: 'all', system: true } as const
    saveAlerts(all)
    const first = localStorage.getItem(ALERTS_KEY)!
    const open = vi.fn()
    const { result } = renderHook(() => useAlerts(open))
    announceMotion(result.current, 1)
    const click = shown[0].onclick!

    saveAlerts({ choice: 'off', system: true })
    const off = localStorage.getItem(ALERTS_KEY)!
    saveAlerts(all)
    const restored = localStorage.getItem(ALERTS_KEY)!
    expect(JSON.parse(restored)).toEqual({ ...all, revision: expect.any(String) })
    expect(JSON.parse(restored).revision).not.toBe(JSON.parse(first).revision)

    // Different tags ensure only the revision check can retire the first notice.
    const write = vi.spyOn(Storage.prototype, 'setItem')
    announceMotion(result.current, 2)
    expectRetired(shown[0], click)
    const fresh = shown[1].onclick!
    fireEvent(window, new StorageEvent('storage', { key: ALERTS_KEY, oldValue: first, newValue: off }))
    fireEvent(window, new StorageEvent('storage', { key: ALERTS_KEY, oldValue: off, newValue: restored }))
    expect(result.current.settings).toEqual(all)
    expect(shown[1].close).not.toHaveBeenCalled()
    expect(shown[1].onclick).toBe(fresh)
    expect(open).not.toHaveBeenCalled()
    act(fresh)
    expect(open).toHaveBeenCalledTimes(1)
    expect(open).toHaveBeenCalledWith(expect.objectContaining({ key: 'front:2' }))
    expect(write).not.toHaveBeenCalled()
  })

  it('retires legacy notices on delayed All → Off → All without applying the intermediate choice', () => {
    const all = JSON.stringify({ choice: 'all', system: true })
    const off = JSON.stringify({ choice: 'off', system: true })
    localStorage.setItem(ALERTS_KEY, all)
    const open = vi.fn()
    const { result } = renderHook(() => useAlerts(open))
    announceMotion(result.current)
    const click = shown[0].onclick!
    localStorage.setItem(ALERTS_KEY, off)
    localStorage.setItem(ALERTS_KEY, all)
    const write = vi.spyOn(Storage.prototype, 'setItem')
    fireEvent(window, new StorageEvent('storage', { key: ALERTS_KEY, oldValue: all, newValue: off }))
    expectRetired(shown[0], click)
    expect(open).not.toHaveBeenCalled()
    expect(result.current.settings).toEqual({ choice: 'all', system: true })
    announceMotion(result.current)
    fireEvent(window, new StorageEvent('storage', { key: ALERTS_KEY, oldValue: off, newValue: all }))
    expect(shown[1].close).not.toHaveBeenCalled()
    act(shown[1].onclick!)
    expect(open).toHaveBeenCalledTimes(1)
    expect(write).not.toHaveBeenCalled()
  })

  it.each(['off', 'disable'])('merges an explicit %s with another tab’s undelivered settings', async edit => {
    saveAlerts({ choice: 'all', system: true })
    await open()
    const toggle = await openSettings()
    const filter = screen.getByLabelText<HTMLSelectElement>('While this page is open')
    saveAlerts({ choice: 'people', system: edit === 'disable' })
    if (edit === 'off') fireEvent.change(filter, { target: { value: 'off' } })
    else fireEvent.click(toggle)
    const choice = edit === 'off' ? 'off' : 'people'
    expect(filter.value).toBe(choice)
    expect(loadAlerts()).toEqual({ choice, system: false })
  })

  it.each(['expired permission', 'constructor failure', 'click'])('respects Off before storage delivery: %s', async race => {
    saveAlerts({ choice: 'all', system: true })
    await open()
    await setHidden(true)
    await announce({})
    const click = shown[0].onclick!
    const off = { choice: 'off', system: true } as const
    let written: string | undefined
    if (race === 'constructor failure') {
      // Tab B saves Off between tab A checking the filter and handling the failure.
      vi.stubGlobal('Notification', class {
        static permission = 'granted'
        constructor() {
          written = saveAlerts(off)
          throw new TypeError('Illegal constructor')
        }
      })
    } else {
      written = saveAlerts(off)
      FakeNotification.permission = 'denied'
    }
    if (race === 'click') act(click)
    else await announce({ id: 8, type: 'MOTION' })
    expectRetired(shown[0], click)
    expect(toasts()).toHaveLength(0)
    expect(shown).toHaveLength(1)
    expect(localStorage.getItem(ALERTS_KEY)).toBe(written)
  })

  it.each(['read', 'write'])('keeps the in-memory choice after a storage %s failure', failure => {
    saveAlerts({ choice: 'people', system: true })
    const { result } = renderHook(() => useAlerts(vi.fn()))
    const blocked = () => { throw new Error('Storage blocked') }
    if (failure === 'read') vi.spyOn(Storage.prototype, 'getItem').mockImplementation(blocked)
    else vi.spyOn(Storage.prototype, 'setItem').mockImplementation(blocked)
    act(() => result.current.change({ choice: 'all' }))
    fireEvent(window, new StorageEvent('storage', { key: ALERTS_KEY }))
    announceMotion(result.current)
    expect(result.current.settings).toEqual({ choice: 'all', system: true })
    expect(shown).toHaveLength(1)
    expect(result.current.toasts).toHaveLength(1)
  })

  it.each(['unmount', 'close', 'all', 'off', 'disable', 'other tab', 'restored filter'])('ignores a late permission grant after %s', async change => {
    const view = await open()
    const toggle = await openSettings()
    let grant!: () => void
    FakeNotification.requestPermission.mockReturnValueOnce(new Promise<string>(resolve => {
      grant = () => resolve('granted')
    }))
    fireEvent.click(toggle)
    expect(FakeNotification.requestPermission).toHaveBeenCalledTimes(1)
    if (change === 'other tab') saveAlerts({ choice: 'off', system: false }) // Storage event still pending.
    else if (change === 'restored filter') {
      saveAlerts({ choice: 'off', system: false })
      const off = localStorage.getItem(ALERTS_KEY)
      localStorage.removeItem(ALERTS_KEY)
      fireEvent(window, new StorageEvent('storage', { key: ALERTS_KEY, oldValue: null, newValue: off }))
    } else if (change === 'unmount') view.unmount()
    else if (change === 'close') fireEvent.click(screen.getByRole('button', { name: 'Close' }))
    else if (change === 'disable') {
      // A newer permission request completes first. The user then turns notifications off.
      fireEvent.click(toggle)
      await wait()
      expect(toggle.checked).toBe(true)
      fireEvent.click(toggle)
    } else {
      fireEvent.change(screen.getByLabelText('While this page is open'), { target: { value: change } })
    }
    const saved = localStorage.getItem(ALERTS_KEY)
    await act(async () => { grant() })
    expect(localStorage.getItem(ALERTS_KEY)).toBe(saved)
    const choice = change === 'all' ? 'all' : change === 'off' || change === 'other tab' ? 'off' : 'people'
    expect(loadAlerts()).toEqual({ choice, system: false })
    if (change === 'other tab') expect(screen.getByLabelText<HTMLSelectElement>('While this page is open').value).toBe('off')
    if (change === 'all' || change === 'disable') expect(toggle.checked).toBe(false)
    if (change === 'close') {
      await setHidden(true)
      await announce({})
      expect(shown).toHaveLength(0)
      expect(toasts()).toHaveLength(1)
    }
  })

  it.each(['denied', 'rejected'])('keeps in-page alerts when permission is %s', async result => {
    if (result === 'denied') FakeNotification.permission = 'denied'
    else FakeNotification.requestPermission.mockRejectedValueOnce(new Error('blocked'))
    await open()
    const toggle = await openSettings()
    fireEvent.click(toggle)
    await wait()
    expect(toggle.checked).toBe(false)
    expect(screen.getByText(/Notifications are blocked/)).toBeDefined()
    await setHidden(true)
    await announce({})
    expect(shown).toHaveLength(0)
    expect(toasts()).toHaveLength(1)
  })
})

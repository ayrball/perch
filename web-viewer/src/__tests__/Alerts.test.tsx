import { describe, it, expect, vi, beforeEach } from 'vitest'
import { act, fireEvent, render, screen } from '@testing-library/react'
import { App } from '../App'
import { TOAST_MS } from '../components/Toasts'
import { STEADY_MS } from '../hooks/useEventStreams'
import { HIDDEN_GRACE_MS } from '../hooks/usePageInUse'
import type { PerchEvent } from '../lib/api'
import { saveAlerts } from '../lib/alerts'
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
  const shown: { title: string; onclick?: () => void; close: () => void }[] = []
  class FakeNotification {
    static permission = 'granted'
    static requestPermission = vi.fn(async () => FakeNotification.permission)
    onclick?: () => void
    close = vi.fn()
    constructor(readonly title: string) {
      shown.push(this)
    }
  }

  beforeEach(() => {
    shown.length = 0
    FakeNotification.permission = 'granted'
    vi.stubGlobal('isSecureContext', true)
    vi.stubGlobal('Notification', FakeNotification)
  })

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
    // The wake-up poll fails identity. The next search immediately finds the original camera.
    network.mockResolvedValueOnce(jsonResponse(makeStatus({ cameraId: 'different' })))
    await setHidden(false)
    await wait()
    expect(count('/api/events/stream')).toBe(2)
    expect(toasts()).toHaveLength(1)
    if (removed) {
      const oldValue = localStorage.getItem(STORAGE_KEY)
      act(() => { window.dispatchEvent(new StorageEvent('storage', { key: STORAGE_KEY, oldValue, newValue: '[]' })) })
      await wait()
      expect(toasts()).toHaveLength(0)
    }
    act(() => shown[0].onclick!())
    expect(!!screen.queryByRole('button', { name: 'Back' })).toBe(!removed)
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
    act(() => shown[0].onclick!())
    expect(screen.queryByRole('button', { name: 'Back' })).toBeNull()
    act(() => shown[1].onclick!())
    expect(screen.getByRole('button', { name: 'Back' })).toBeDefined()
  })

  it('are only turned on when the browser allows them', async () => {
    FakeNotification.permission = 'denied'
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }))
    await wait()
    const toggle = screen.getByRole<HTMLInputElement>('switch', { name: 'Also when the page is in the background' })
    fireEvent.click(toggle)
    await wait()
    expect(toggle.checked).toBe(false)
    expect(screen.getByText(/Notifications are blocked/)).toBeDefined()
  })
})

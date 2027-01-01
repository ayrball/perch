import { act, fireEvent, render, screen, within } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { App } from '../App'
import { PerchClient } from '../lib/api'
import { loadCameras, saveCameras, saveMode } from '../lib/cameras'
import { STATUS_POLL_MS } from '../lib/cameraLink'
import { HIDDEN_GRACE_MS } from '../hooks/usePageInUse'
import { FakePeerConnection, installFakeRtc } from '../test-utils/fakeRtc'
import { makeCamera, makeEvent, makeStatus } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone, trackObjectUrls } from '../test-utils/network'

const wait = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const button = (name: string) => screen.getByRole('button', { name })
const click = (name: string) => fireEvent.click(button(name))
const start = new Date(2026, 11, 22, 12).getTime()
const guest = 'g0123456789abcdef.' + 'aB0z'.repeat(8)
const ready = { clipId: 1, clipState: 'ready' as const, clipStart: start, clipSeconds: 30, timestamp: start + 10000 }

beforeEach(() => {
  vi.useFakeTimers()
  vi.setSystemTime(start + 60000)
  installFakeRtc()
  trackObjectUrls()
})

async function open(access?: 'live' | 'clips', second = false) {
  const token = access ? guest : 'secret-token'
  const front = fakePhone({ token, status: makeStatus({ access, hosts: ['front.local'] }),
    events: [makeEvent({ ...ready, hasSnapshot: true }), makeEvent({ ...ready, id: 2, timestamp: start + 15000, type: 'MESSAGE' })] })
  const garden = fakePhone({
    status: makeStatus({ cameraId: 'cam-2', cameraName: 'Garden', hosts: ['garden.local'], paused: true }),
    events: [makeEvent({ ...ready, timestamp: start + 11000, clipStart: start + 5000, clipSeconds: 10, type: 'PET' })],
  })
  const network = fakeNetwork({ 'front.local:8080': front, 'garden.local:8080': garden })
  vi.stubGlobal('fetch', network)
  saveCameras([makeCamera({ hosts: ['front.local'], token }),
    ...(second ? [makeCamera({ hosts: ['garden.local'], id: 'cam-2', name: 'Garden' })] : [])])
  const view = render(<App />)
  await wait()
  await wait()
  return { network, front, view }
}

describe('Family access', () => {
  it('sends only the guest identifier in hello and leaves other codes unchanged', async () => {
    for (const token of [guest, guest + 'x', guest.replace('.', '-'), 'owner-code']) {
      const fetch = vi.fn(async (_url: string, _init?: RequestInit) => Response.json({}))
      await new PerchClient({ controlUrl: 'http://phone.local', token, fetch }).getProof('nonce')
      const [url, init] = fetch.mock.calls[0]
      expect(url).toBe('http://phone.local/api/hello?challenge=nonce' + (token === guest ? '&guest=g0123456789abcdef' : ''))
      expect(new Headers(init?.headers).has('Authorization')).toBe(false)
    }
  })

  it.each(['live', 'clips'] as const)('keeps controls, calls and camera settings out of %s', async access => {
    const { network } = await open(access)
    click('Open Front door')
    await wait()
    expect(screen.getByText('View only')).toBeDefined()
    expect(screen.queryByRole('button', { name: 'Settings' })).toBeNull()
    expect(screen.queryByRole('button', { name: 'Listen' })).toBeNull()
    expect(screen.queryByRole('button', { name: 'Light' })).toBeNull()
    click('Back')
    click('Settings')
    await wait()
    expect(button('Remove Front door')).toBeDefined()
    expect(network.requests().some(request => /settings|messages|call/.test(request))).toBe(false)
    click('Close')
    click('Health')
    expect(screen.queryByText('Battery')).toBeNull()
    expect(document.body.textContent).not.toContain('front.local')
  })

  it('does not request any event data for live access in a mixed household', async () => {
    saveMode('day')
    const { network } = await open('live', true)
    expect(network.requests().some(r => r.includes('front.local:8080/api/events'))).toBe(false)
    expect(network.requests()).toContain('GET garden.local:8080/api/events')
    expect(screen.getAllByRole('listitem')).toHaveLength(1)
  })

  it('allows clips and snapshots, omits visitor audio, and closes playback on downgrade', async () => {
    saveMode('day')
    const { network, front } = await open('clips')
    expect(front.streams.size).toBe(1)
    expect(screen.queryByRole('button', { name: 'Play message' })).toBeNull()
    expect(network.requests()).toContain('GET front.local:8080/api/events/1/snapshot')
    click('Open selected event')
    await wait()
    expect(screen.getByLabelText('Clip')).toBeDefined()
    front.status.access = 'live'
    await wait(STATUS_POLL_MS)
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(front.streams.size).toBe(0)
    expect(screen.queryByRole('listitem')).toBeNull()
  })
})

describe('Review and wall', () => {
  it('scrubs to a thumbnail and aligns another camera by wall time, including gaps', async () => {
    saveMode('day')
    const { network } = await open(undefined, true)
    expect(screen.getByText(/2 cameras · 2 local clips/)).toBeDefined()
    fireEvent.change(screen.getByLabelText('Browse events'), { target: { value: '0' } })
    click('Open selected event')
    await wait()
    const dialog = within(screen.getByRole('dialog'))
    const main = dialog.getByLabelText<HTMLVideoElement>('Clip')
    fireEvent.loadedMetadata(main)
    expect(main.currentTime).toBe(7)
    expect(network.requests()).not.toContain('GET garden.local:8080/api/clips/1/video')
    fireEvent.click(dialog.getByRole('button', { name: 'Garden' }))
    await wait()
    const follower = dialog.getByLabelText<HTMLVideoElement>('Clip from Garden')
    fireEvent.loadedMetadata(follower)
    expect(follower.currentTime).toBe(2)
    expect(follower.muted).toBe(true)
    fireEvent.play(main)
    main.currentTime = 9
    fireEvent.timeUpdate(main)
    expect(follower.currentTime).toBe(4)
    fireEvent.pause(main)
    fireEvent.change(dialog.getByLabelText('Position'), { target: { value: '15' } })
    expect(dialog.getByText('No recording at this time')).toBeDefined()
    expect(dialog.queryByLabelText('Clip from Garden')).toBeNull()
  })

  it('persists layout and drag order without replacing streams, and supports two taps', async () => {
    await open(undefined, true)
    click('Stack')
    const [a, b] = screen.getAllByTestId('tile')
    fireEvent.dragStart(a, { dataTransfer: { setData: vi.fn() } })
    fireEvent.dragOver(b)
    fireEvent.drop(b)
    expect(loadCameras().map(camera => camera.name)).toEqual(['Garden', 'Front door'])
    expect(FakePeerConnection.instances).toHaveLength(2)
    click('Health')
    expect(screen.getByText('Recording paused')).toBeDefined()
    click('Wall')
    expect(button('Stack').getAttribute('aria-pressed')).toBe('true')
    click('Reorder')
    click('Position 2, Front door')
    click('Position 1, Garden')
    expect(loadCameras()[0].name).toBe('Front door')
  })

  it('uses the primary clip for picture-in-picture and keeps its controls in fullscreen', async () => {
    const props = ['pictureInPictureEnabled', 'fullscreenEnabled']
    try {
      for (const key of props) Object.defineProperty(document, key, { configurable: true, value: true })
      saveMode('day')
      await open()
      click('Open selected event')
      await wait()
      const clip = screen.getByLabelText('Clip')
      const dialog = screen.getByRole('dialog')
      const pip = vi.fn(async () => {})
      const full = vi.fn(async () => {})
      Object.assign(clip, { requestPictureInPicture: pip })
      Object.assign(dialog, { requestFullscreen: full })
      click('Picture-in-picture')
      click('Fullscreen')
      expect(pip).toHaveBeenCalledOnce()
      expect(full).toHaveBeenCalledOnce()
    } finally {
      for (const key of props) Reflect.deleteProperty(document, key)
    }
  })

  it('keeps only the floating live video connected after the background grace period', async () => {
    const { view } = await open()
    const video = screen.getByLabelText('Live video from Front door')
    const original = Object.getOwnPropertyDescriptor(document, 'hidden')
    try {
      fireEvent(video, new Event('enterpictureinpicture'))
      Object.defineProperty(document, 'hidden', { configurable: true, value: true })
      fireEvent(document, new Event('visibilitychange'))
      await wait(HIDDEN_GRACE_MS + 1)
      expect(FakePeerConnection.instances[0].closed).toBe(false)
      fireEvent(video, new Event('leavepictureinpicture'))
      expect(FakePeerConnection.instances[0].closed).toBe(true)
    } finally {
      view.unmount()
      if (original) Object.defineProperty(document, 'hidden', original)
      else Reflect.deleteProperty(document, 'hidden')
    }
  })
})

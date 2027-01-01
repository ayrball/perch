import { describe, it, expect, vi, beforeEach } from 'vitest'
import { act, fireEvent, render, screen, within } from '@testing-library/react'
import { App } from '../App'
import { DOUBLE_CLICK_MS } from '../components/PictureSurface'
import { SETTLE_MS } from '../hooks/useAdjust'
import { IDLE_MS } from '../hooks/useIdle'
import { HOLD_MS } from '../hooks/usePressToTalk'
import type { Status } from '../lib/api'
import { STATUS_POLL_MS } from '../lib/cameraLink'
import { saveCameras, STORAGE_KEY } from '../lib/cameras'
import { FakePeerConnection, installFakeRtc } from '../test-utils/fakeRtc'
import { jsonResponse, makeCamera, makeMessage, makeStatus } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone, type FakePhone } from '../test-utils/network'

const HOST = '10.0.0.1:8080'
const wait = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const button = (name: string | RegExp) => screen.getByRole('button', { name })
const click = (name: string | RegExp) => fireEvent.click(button(name))
const alert = () => screen.getByRole('alert').textContent

let phone: FakePhone
let network: ReturnType<typeof fakeNetwork>

const bodies = (path: string) =>
  network.mock.calls.filter(([url]) => new URL(url).pathname === path).map(([, init]) => JSON.parse(String(init?.body ?? '{}')))

async function openLive(status: Partial<Status> = {}) {
  phone.status = makeStatus({ hosts: ['10.0.0.1'], ...status })
  render(<App />)
  await wait()
  click(/^Open Front door/)
  await wait()
}

/** A 1000 x 1000 element with a 16:9 picture in it. */
async function showPicture() {
  act(() => FakePeerConnection.instances.slice(-1)[0]!.simulateTrack())
  const video = document.querySelector('video')!
  const size = { clientWidth: 1000, clientHeight: 1000, videoWidth: 1600, videoHeight: 900 }
  for (const [key, value] of Object.entries(size)) Object.defineProperty(video, key, { configurable: true, value })
  fireEvent(video, new Event('resize'))
  const surface = button('Focus on the middle of the picture')
  surface.getBoundingClientRect = () => ({ left: 0, top: 218.75, width: 1000, height: 562.5 }) as DOMRect
  return surface
}

beforeEach(() => {
  vi.useFakeTimers()
  installFakeRtc()
  phone = fakePhone()
  network = fakeNetwork({ [HOST]: phone })
  vi.stubGlobal('fetch', network)
  saveCameras([makeCamera({ hosts: ['10.0.0.1'] })])
})

describe('controls', () => {
  it('keeps the picture, people, siren and controls during a recording gap', async () => {
    await openLive({ recording: false, recordingGap: true, people: 1 })
    const surface = await showPicture()
    expect(screen.getByText('Person in view, Not recording')).toBeDefined()
    expect(button('Pause recording').hasAttribute('disabled')).toBe(false)
    phone.status = { ...phone.status, sirenActive: true }
    await wait(STATUS_POLL_MS)
    expect(screen.getByText('Siren is on, Not recording')).toBeDefined()
    expect(button('Focus on the middle of the picture')).toBe(surface)
    phone.status = { ...phone.status, recording: true, sirenActive: false }
    await wait(STATUS_POLL_MS)
    expect(screen.queryByText(/Not recording/)).toBeNull()
    expect(screen.getByText('Person in view')).toBeDefined()
  })

  it('warns over a stalled picture and clears on recovery before recording starts', async () => {
    await openLive({ recording: false })
    await showPicture()
    phone.status = { ...phone.status, cameraUnavailable: true }
    await wait(STATUS_POLL_MS)
    expect(screen.getByText('Camera unavailable. Not recording.')).toBeDefined()
    expect(screen.queryByText('Live')).toBeNull()
    expect(button('Pause recording').hasAttribute('disabled')).toBe(false)
    phone.status = { ...phone.status, cameraUnavailable: false }
    await wait(STATUS_POLL_MS)
    expect(screen.queryByText(/Camera unavailable/)).toBeNull()
    expect(screen.getByText('Live')).toBeDefined()
  })

  it('shows the light at once, and takes it back when the camera refuses', async () => {
    await openLive()
    click('Light')
    expect(button('Light').getAttribute('aria-pressed')).toBe('true')
    await wait()
    expect(bodies('/api/flashlight')).toEqual([{ on: true }])

    network.mockResolvedValueOnce(jsonResponse({ error: 'The light is busy' }, 409))
    click('Light')
    expect(button('Light').getAttribute('aria-pressed')).toBe('false')
    await wait()
    expect(button('Light').getAttribute('aria-pressed')).toBe('true')
    expect(alert()).toBe('The light is busy')
  })

  it('asks before the siren sounds, and stops it without asking', async () => {
    await openLive()
    click('Siren')
    expect(screen.getByRole('alertdialog')).toBeDefined()

    fireEvent.keyDown(screen.getByRole('alertdialog'), { key: 'Escape' })
    expect(screen.queryByRole('alertdialog')).toBeNull()
    expect(button('Back')).toBeDefined()
    expect(bodies('/api/siren')).toEqual([])

    click('Siren')
    click('Sound siren')
    await wait()
    expect(bodies('/api/siren')).toEqual([{ seconds: 10 }])
    click('Stop siren')
    await wait()
    expect(network.requests()).toContain(`POST ${HOST}/api/siren/stop`)
  })

  it('says when a flip takes effect', async () => {
    await openLive()
    click('Flip camera')
    await wait()
    expect(screen.getByText('The camera flips when the current clip ends.')).toBeDefined()
  })

  it('keeps the warning until pause is confirmed and never assumes resume started recording', async () => {
    await openLive({ recording: false, cameraUnavailable: true })
    click('Pause recording')
    expect(screen.getByText('Camera unavailable. Not recording.')).toBeDefined()
    expect(screen.queryByText(/recording paused/i)).toBeNull()
    await wait()
    expect(screen.queryByText(/Camera unavailable/)).toBeNull()
    expect(screen.getByText('Live, recording paused')).toBeDefined()
    expect(screen.queryByText(/live picture goes on/i)).toBeNull()
    click('Resume recording')
    await wait()
    expect(screen.getByText('Camera unavailable. Not recording.')).toBeDefined()
    expect(screen.getByText('Resume requested.')).toBeDefined()
    expect(screen.queryByText(/Recording again|recording paused/i)).toBeNull()
  })

  it('keeps the warning when pause fails', async () => {
    await openLive({ recording: false, cameraUnavailable: true })
    network.mockResolvedValueOnce(jsonResponse({ error: 'Pause failed' }, 409))
    click('Pause recording')
    await wait()
    expect(alert()).toBe('Pause failed')
    expect(screen.getByText('Camera unavailable. Not recording.')).toBeDefined()
    expect(button('Pause recording')).toBeDefined()
  })

  it('pauses and resumes recording', async () => {
    await openLive()
    click('Pause recording')
    await wait()
    expect(screen.getByText('Live, recording paused')).toBeDefined()
    click('Resume recording')
    await wait()
    expect(bodies('/api/recording')).toEqual([{ on: false }, { on: true }])
  })

  it('restarts the camera after a question, and changes the night mode', async () => {
    await openLive()
    click('Picture')
    await wait()
    click('Restart camera')
    click('Restart')
    await wait()
    expect(network.requests()).toContain(`POST ${HOST}/api/camera/restart`)

    const night = within(screen.getByRole('group', { name: 'Night mode' }))
    fireEvent.click(night.getByRole('button', { name: 'On' }))
    expect(night.getByRole('button', { name: 'On' }).getAttribute('aria-pressed')).toBe('true')
    await wait()
    expect(phone.settings.nightMode).toBe('ON')
  })

  it('leaves out what this camera does not have', async () => {
    await openLive({ limits: { minZoom: 1, maxZoom: 1, minExposure: 0, maxExposure: 0, light: false } })
    expect(screen.queryByRole('slider', { name: 'Zoom' })).toBeNull()
    click('Picture')
    expect(screen.queryByRole('slider', { name: 'Brightness' })).toBeNull()
    click('Light')
    expect(alert()).toBe('This camera has no light.')
    expect(bodies('/api/flashlight')).toEqual([])
  })

  it('Escape closes a panel first, then the camera', async () => {
    await openLive()
    click('Messages')
    fireEvent.keyDown(window, { key: 'Escape' })
    expect(screen.queryByRole('heading', { name: 'Messages' })).toBeNull()
    fireEvent.keyDown(window, { key: 'Escape' })
    expect(screen.queryByRole('button', { name: 'Back' })).toBeNull()
  })

  it('fades after a while with a mouse, and never on a touch screen', async () => {
    const overlay = () => document.querySelector('.overlay')!.className
    await openLive()
    await wait(IDLE_MS * 2)
    expect(overlay()).toBe('overlay')
    click('Back')
    vi.stubGlobal('matchMedia', () => ({ matches: true }))
    click(/^Open Front door/)
    await wait(IDLE_MS)
    expect(overlay()).toBe('overlay idle')
    fireEvent.pointerMove(window)
    expect(overlay()).toBe('overlay')
  })
})

describe('zoom', () => {
  const zoom = () => screen.getByRole('slider', { name: 'Zoom' }).getAttribute('aria-valuetext')

  it('follows the slider, sends about five changes per second, and then shows the value of the camera', async () => {
    await openLive()
    const slider = screen.getByRole('slider', { name: 'Zoom' })
    for (let step = 1; step <= 20; step++) {
      fireEvent.change(slider, { target: { value: String(Math.log(1 + step / 10)) } })
      await wait(25)
    }
    expect(zoom()).toBe('3.0 times')
    await wait(400)
    const sent = bodies('/api/camera').map(body => body.zoom)
    expect(sent.length).toBeLessThanOrEqual(4)
    expect(sent.slice(-1)[0]).toBeCloseTo(3, 1)

    phone.status = { ...phone.status, zoom: 2.5 }
    await wait(SETTLE_MS + STATUS_POLL_MS)
    expect(zoom()).toBe('2.5 times')
  })

  it('stays within the limits', async () => {
    await openLive({ zoom: 7.5 })
    click('Zoom in')
    await wait()
    expect(bodies('/api/camera')).toEqual([{ zoom: 8 }])
  })

  it('zooms with the wheel and a double click', async () => {
    await openLive()
    const surface = await showPicture()
    const wheel = new WheelEvent('wheel', { deltaY: -200, cancelable: true })
    act(() => void surface.dispatchEvent(wheel))
    expect(wheel.defaultPrevented).toBe(true)
    await wait(300)
    expect(bodies('/api/camera')[0].zoom).toBeCloseTo(1.35)
    fireEvent.doubleClick(surface)
    await wait(300)
    expect(bodies('/api/camera').slice(-1)[0]).toEqual({ zoom: 1 })
    fireEvent.doubleClick(surface)
    await wait(300)
    expect(bodies('/api/camera').slice(-1)[0]).toEqual({ zoom: 2 })
  })
})

describe('the picture', () => {
  it('focuses where you click, measured on the picture and not on the black edges', async () => {
    await openLive()
    const surface = await showPicture()
    expect(surface.parentElement!.style).toMatchObject({ top: '218.75px', height: '562.5px', width: '1000px' })
    fireEvent.click(surface, { detail: 1, clientX: 250, clientY: 500 })
    expect(bodies('/api/camera')).toEqual([])
    await wait(DOUBLE_CLICK_MS)
    expect(bodies('/api/camera')).toEqual([{ focus: { x: 0.25, y: 0.5 } }])
    expect(screen.getByTestId('ring').style.left).toBe('25%')
    await wait(2000)
    expect(screen.queryByTestId('ring')).toBeNull()
  })

  it('does not focus on a double click, and says when the focus is fixed', async () => {
    await openLive()
    const surface = await showPicture()
    fireEvent.click(surface, { detail: 1, clientX: 250, clientY: 500 })
    fireEvent.click(surface, { detail: 2, clientX: 250, clientY: 500 })
    await wait(DOUBLE_CLICK_MS * 2)
    expect(bodies('/api/camera')).toEqual([])

    network.mockResolvedValueOnce(jsonResponse({ error: 'This camera has a fixed focus' }, 409))
    fireEvent.click(surface, { detail: 0 })
    await wait()
    expect(alert()).toBe('This camera has a fixed focus')
  })

  it('hides stale boxes on a frozen picture and restores them after recovery', async () => {
    await openLive({ recording: false, people: 1, objects: [{ kind: 'person', x: 0, y: 0, w: 0.2, h: 0.5 }] })
    await showPicture()
    expect(screen.getByTestId('box')).toBeDefined()
    phone.status = { ...phone.status, cameraUnavailable: true }
    await wait(STATUS_POLL_MS)
    expect(screen.queryByTestId('box')).toBeNull()
    expect(screen.queryByText('Person in view')).toBeNull()
    phone.status = { ...phone.status, cameraUnavailable: false }
    await wait(STATUS_POLL_MS)
    expect(screen.getByTestId('box')).toBeDefined()
  })

  it('has boxes around what was recognised, but not while the zoom changes or when they are off', async () => {
    await openLive({ people: 1, objects: [{ kind: 'person', x: 0.25, y: 0.1, w: 0.2, h: 0.5 }] })
    await showPicture()
    expect(screen.getByTestId('box').style).toMatchObject({ left: '25%', top: '10%', width: '20%', height: '50%' })
    click('Zoom in')
    expect(screen.queryByTestId('box')).toBeNull()
    await wait(SETTLE_MS + 500)
    expect(screen.getByTestId('box')).toBeDefined()
    click(/^Boxes/)
    expect(screen.queryByTestId('box')).toBeNull()
    expect(localStorage.getItem('perch.viewer.boxes')).toBe('off')
  })
})

describe('sound', () => {
  const sounds = () => FakePeerConnection.instances.filter(pc => pc.transceivers[0]?.kind === 'audio')
  const track = { stop: vi.fn(), onended: null }

  function secure() {
    vi.stubGlobal('isSecureContext', true)
    const getUserMedia = vi.fn(async () => ({ getAudioTracks: () => [track] }))
    vi.stubGlobal('navigator', Object.assign(Object.create(navigator), { mediaDevices: { getUserMedia } }))
    return getUserMedia
  }

  it('listens on demand and hangs up with Back', async () => {
    await openLive()
    expect(sounds()).toHaveLength(0)
    click('Listen')
    await wait()
    act(() => sounds()[0].simulateTrack('audio'))
    const speaker = screen.getByTestId<HTMLAudioElement>('speaker')
    expect(speaker.srcObject).not.toBeNull()
    expect(speaker.muted).toBe(false)
    click('Back')
    expect(sounds()[0].closed).toBe(true)
  })

  it.each([
    [{ micAllowed: false }, /allow the microphone/],
    [{ viewersCanHear: false }, /Live sound is off/]
  ])('says why there is nothing to hear: %o', async (settings, reason) => {
    phone.settings = { ...phone.settings, ...settings }
    await openLive({ canHear: false })
    click('Listen')
    expect(alert()).toMatch(reason)
    expect(sounds()).toHaveLength(0)
  })

  it('talks while the button is held', async () => {
    secure()
    await openLive()
    fireEvent.pointerDown(button('Talk'), { button: 0 })
    await wait(HOLD_MS)
    act(() => sounds()[0].simulateState('connected'))
    expect(screen.getByText('Speak now')).toBeDefined()
    // Only talking: the sound of the camera stays silent.
    expect(screen.getByTestId<HTMLAudioElement>('speaker').muted).toBe(true)
    fireEvent.pointerUp(button('Talk'))
    fireEvent.click(button('Talk'))
    expect(button('Talk').getAttribute('aria-pressed')).toBe('false')
    expect(sounds()[0].closed).toBe(true)
  })

  it.each([
    ['tap', () => (fireEvent.pointerDown(button('Talk'), { button: 0 }), fireEvent.pointerUp(button('Talk')), fireEvent.click(button('Talk')))],
    ['Space', () => (fireEvent.keyDown(button('Talk'), { key: ' ' }), fireEvent.keyUp(button('Talk'), { key: ' ' }))],
    ['screen reader', () => fireEvent.click(button('Talk'))]
  ])('starts and stops with a short press: %s', async (_name, press) => {
    secure()
    await openLive()
    press()
    await wait(5000)
    expect(button('Talk').getAttribute('aria-pressed')).toBe('true')
    press()
    expect(button('Talk').getAttribute('aria-pressed')).toBe('false')
    expect(track.stop).toHaveBeenCalled()
  })

  it('holding Space talks until it is released, and key repeat changes nothing', async () => {
    const getUserMedia = secure()
    await openLive()
    fireEvent.keyDown(button('Talk'), { key: ' ' })
    for (let i = 0; i < 5; i++) {
      await wait(100)
      fireEvent.keyDown(button('Talk'), { key: ' ', repeat: true })
    }
    expect(getUserMedia).toHaveBeenCalledTimes(1)
    fireEvent.keyUp(button('Talk'), { key: ' ' })
    expect(button('Talk').getAttribute('aria-pressed')).toBe('false')
  })

  it('stops when the window loses the held key', async () => {
    secure()
    await openLive()
    fireEvent.keyDown(button('Talk'), { key: ' ' })
    await wait(1000)
    fireEvent.blur(window)
    expect(button('Talk').getAttribute('aria-pressed')).toBe('false')
  })

  it('offers typing instead of talking on a page without https', async () => {
    await openLive()
    expect(screen.queryByRole('button', { name: 'Talk' })).toBeNull()
    click('Say something')
    await wait()
    expect(screen.getByText(/only lets a page use the microphone over https or on localhost/)).toBeDefined()
    const field = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'Say something' })
    expect(document.activeElement).toBe(field)
    fireEvent.change(field, { target: { value: ' One moment, please ' } })
    fireEvent.keyDown(field, { key: 'Enter' })
    await wait()
    expect(phone.said).toEqual(['One moment, please'])
    expect(field.value).toBe('')
  })
})

describe('stored messages', () => {
  const list = () => within(screen.getByRole('list', { name: 'Stored messages' }))

  it('keeps a draft through first connect but clears it when the pairing is removed and added again', async () => {
    let answer!: (response: Response) => void
    network.mockImplementationOnce(() => new Promise(resolve => { answer = resolve }))
    render(<App />)
    click(/^Open Front door/)
    click('Messages')
    const draft = () => screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'Say something' })
    fireEvent.change(draft(), { target: { value: 'Leave it here' } })
    answer(jsonResponse(phone.status))
    await wait()
    await wait()
    expect(draft().value).toBe('Leave it here')
    const oldValue = localStorage.getItem(STORAGE_KEY)
    act(() => { window.dispatchEvent(new StorageEvent('storage', { key: STORAGE_KEY, oldValue, newValue: '[]' })) })
    await wait()
    expect(screen.queryByRole('textbox')).toBeNull()
    click('Messages')
    expect(draft().value).toBe('')
    expect(phone.said).toEqual([])
  })

  it('plays one with one tap, adds and deletes', async () => {
    await openLive()
    click('Messages')
    await wait()
    fireEvent.click(list().getByRole('button', { name: 'Say on the camera: Hello. How can I help you?' }))
    await wait()
    expect(phone.said).toEqual(['hello'])
    expect(screen.getByText('Front door says it now.')).toBeDefined()

    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Leave it at the door' } })
    click('Save to list')
    await wait()
    expect(list().getAllByRole('listitem')).toHaveLength(2)

    click('Delete Leave it at the door')
    expect(phone.messages).toHaveLength(2)
    click('Delete')
    await wait()
    expect(list().getAllByRole('listitem')).toHaveLength(1)
  })

  it('plays a recorded voice in the browser', async () => {
    phone.messages = [makeMessage({ id: 'v1', name: 'Dad', text: null, seconds: 4 })]
    Object.assign(URL, { createObjectURL: () => 'blob:x', revokeObjectURL: () => {} })
    await openLive()
    click('Messages')
    await wait()
    click('Listen here to Dad')
    await wait()
    expect(network.requests()).toContain(`GET ${HOST}/api/messages/v1/audio`)
    expect(button('Pause')).toBeDefined()
    expect(phone.said).toEqual([])
  })
})

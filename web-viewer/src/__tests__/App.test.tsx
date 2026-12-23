import { describe, it, expect, vi, beforeEach } from 'vitest'
import { act, fireEvent, render, screen, within } from '@testing-library/react'
import { App } from '../App'
import { nearest } from '../components/CameraSettings'
import { SLIDER_PAUSE_MS } from '../components/fields'
import { loadCameras, saveCameras } from '../lib/cameras'
import { installFakeRtc } from '../test-utils/fakeRtc'
import { makeCamera, makeMessage, makeStatus, pairingCode } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone, type FakePhone } from '../test-utils/network'

const wait = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const click = (name: string | RegExp) => fireEvent.click(screen.getByRole('button', { name }))
const HOST = '10.0.0.1:8080'
const CODE = pairingCode({ v: 1, ...makeCamera({ hosts: ['10.0.0.1'] }) })
const GARDEN = pairingCode({ v: 1, ...makeCamera({ id: 'cam-2', name: 'Garden', hosts: ['10.0.0.2'] }) })

let phones: Record<string, FakePhone>
let network: ReturnType<typeof fakeNetwork>

const paste = (code: string) => {
  fireEvent.change(screen.getByLabelText('Paste the code from your camera phone'), { target: { value: code } })
  click('Add camera')
}

beforeEach(() => {
  vi.useFakeTimers()
  installFakeRtc()
  phones = { [HOST]: fakePhone({ status: makeStatus({ hosts: ['10.0.0.1'] }) }) }
  network = fakeNetwork(phones)
  vi.stubGlobal('fetch', network)
})

describe('first run', () => {
  it('asks for a code and then shows the camera', async () => {
    render(<App />)
    expect(network).not.toHaveBeenCalled()
    paste('perch1.nonsense')
    expect(screen.getByRole('alert').textContent).toMatch(/not complete/)

    paste(CODE)
    await wait()
    expect(screen.getAllByTestId('tile')).toHaveLength(1)
    expect(loadCameras()).toEqual([makeCamera({ hosts: ['10.0.0.1'] })])
  })

  it('takes nothing from the page address', async () => {
    window.history.replaceState(null, '', `/?control=http://evil.com&token=x&whep=http://evil.com/whep#code=${CODE}`)
    render(<App />)
    await wait(5000)
    expect(network).not.toHaveBeenCalled()
    expect(loadCameras()).toEqual([])
    expect(screen.getByLabelText('Paste the code from your camera phone')).toBeDefined()
  })

  it('warns when the browser cannot keep the camera', async () => {
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('full', 'QuotaExceededError')
    })
    render(<App />)
    paste(CODE)
    await wait()
    expect(screen.getByRole('alert').textContent).toMatch(/can't save your cameras/)
  })
})

describe('views', () => {
  it('remembers Wall or Day', async () => {
    saveCameras([makeCamera({ hosts: ['10.0.0.1'] })])
    const { unmount } = render(<App />)
    await wait()
    expect(screen.getByRole('button', { name: 'Wall' }).getAttribute('aria-pressed')).toBe('true')
    click('Day')
    await wait()
    unmount()
    render(<App />)
    await wait()
    expect(screen.getByRole('button', { name: 'Day' }).getAttribute('aria-pressed')).toBe('true')
    expect(screen.getAllByRole('button', { name: 'Settings' })).toHaveLength(1)
  })
})

describe('Settings', () => {
  const alert = () => screen.getByRole('alert').textContent
  const field = <T extends HTMLElement = HTMLSelectElement>(label: string) => screen.getByLabelText<T>(label)
  const selected = (label: string) => field(label).selectedOptions[0].textContent
  const choose = (label: string, text: string) => {
    const option = [...field(label).options].find(item => item.textContent === text)!
    fireEvent.change(field(label), { target: { value: option.value } })
  }

  async function openSettings() {
    saveCameras([makeCamera({ hosts: ['10.0.0.1'] })])
    render(<App />)
    await wait()
    click('Settings')
    await wait()
  }

  it('shows what the camera uses', async () => {
    phones[HOST].settings = { ...phones[HOST].settings, motionSensitivity: 0.84, driveMaxGb: 0, driveKeepDays: 60 }
    await openSettings()
    expect(field<HTMLInputElement>('Name').value).toBe('Front door')
    expect(selected('Save')).toBe('Only motion')
    expect(selected('Motion sensitivity')).toBe('High')
    expect(selected('Delete Drive clips after')).toBe('60 days')
    expect(selected('Drive space limit')).toBe('No limit')
    expect(screen.getByText('Change this on the camera phone.')).toBeDefined()
    expect(screen.getByText('Battery 87%, charging. 31 °C. Clips use 2.0 GB of 8.0 GB.')).toBeDefined()
  })

  it('saves one change at a time', async () => {
    await openSettings()
    choose('Motion sensitivity', 'Low')
    choose('Drive space limit', '50 GB')
    choose('Alert about', 'People and motion')
    await wait()
    const bodies = network.mock.calls.filter(([, init]) => init?.method === 'POST' && init.body !== 'v=0 offer-sdp')
    expect(bodies.map(([, init]) => JSON.parse(init!.body as string))).toEqual([
      { motionSensitivity: 0.4 },
      { driveMaxGb: 50 },
      { alertsPeopleOnly: false }
    ])
    expect(selected('Motion sensitivity')).toBe('Low')
  })

  it('shows a refused change and puts the real value back', async () => {
    await openSettings()
    phones[HOST].refuseSettings = 400
    choose('Save', 'Everything')
    expect(selected('Save')).toBe('Everything')
    await wait()
    expect(alert()).toBe('Not saved. Invalid value')
    expect(selected('Save')).toBe('Only motion')
  })

  it('puts the real value back when the answer never arrives', async () => {
    await openSettings()
    network.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    choose('Quality', '4K')
    await wait()
    expect(alert()).toBe("Not saved. The camera can't be reached.")
    expect(selected('Quality')).toBe('1080p')
  })

  it('only offers what the camera can record, and says how long the space lasts', async () => {
    phones[HOST].status = makeStatus({ hosts: ['10.0.0.1'], supportedQualities: ['1080p', '4K'], videoQuality: '1080p' })
    await openSettings()
    expect([...field('Quality').options].map(option => option.textContent)).toEqual(['1080p', '4K'])
    choose('Quality', '4K')
    await wait()
    expect(screen.getByText(/^4K fills 10 GB in about 67 minutes of clips\. The phone records 1080p now/)).toBeDefined()
  })

  it('needs the microphone of the camera phone for sound', async () => {
    phones[HOST].settings = { ...phones[HOST].settings, micAllowed: false, greeting: true }
    await openSettings()
    for (const name of ['Record sound', 'Viewers can listen', 'Let visitors leave a message']) {
      expect(screen.getByRole<HTMLInputElement>('switch', { name }).disabled).toBe(true)
    }
    expect(screen.getAllByText('Allow the microphone in the Perch app on the camera phone first.')).toHaveLength(3)
  })

  it('sets up the greeting with a stored message', async () => {
    phones[HOST].messages = [makeMessage(), makeMessage({ id: 'later', name: 'Come back later', text: null })]
    await openSettings()
    fireEvent.click(screen.getByRole('switch', { name: 'Greet visitors' }))
    choose('Wait before speaking', '2 minutes')
    choose('Message', 'Come back later')
    fireEvent.click(screen.getByRole('switch', { name: 'Let visitors leave a message' }))
    await wait()
    expect(phones[HOST].settings).toMatchObject({
      greeting: true,
      greetingDelaySeconds: 120,
      greetingMessageId: 'later',
      takeMessages: true
    })
  })

  it('saves the volume once, after the slider rests', async () => {
    await openSettings()
    network.mockClear()
    for (const value of ['70', '55', '40']) {
      fireEvent.change(screen.getByRole('slider', { name: 'Speaker volume' }), { target: { value } })
      await wait(100)
    }
    await wait(SLIDER_PAUSE_MS)
    expect(network.requests().filter(request => request === `POST ${HOST}/api/settings`)).toHaveLength(1)
    expect(phones[HOST].settings.speakerVolume).toBe(40)
  })

  it('renames the camera when the field is left', async () => {
    await openSettings()
    fireEvent.change(field('Name'), { target: { value: 'Porch' } })
    expect(network.requests()).not.toContain(`POST ${HOST}/api/settings`)
    phones[HOST].status = makeStatus({ hosts: ['10.0.0.1'], cameraName: 'Porch' })
    fireEvent.blur(field('Name'))
    await wait()
    expect(loadCameras()[0].name).toBe('Porch')
    expect(screen.getByRole('heading', { name: 'Porch' })).toBeDefined()
  })

  it('adds and removes cameras', async () => {
    await openSettings()
    click('Add another camera')
    paste(GARDEN)
    await wait()
    expect(loadCameras().map(camera => camera.name)).toEqual(['Front door', 'Garden'])
    expect(screen.getByText(/can't be reached. Its settings/)).toBeDefined()

    click('Front door')
    click('Remove Front door')
    fireEvent.click(within(screen.getByRole('group', { name: 'Remove Front door?' })).getByRole('button', { name: 'Remove camera' }))
    await wait()
    network.mockClear()
    await wait(10_000)
    expect(loadCameras().map(camera => camera.name)).toEqual(['Garden'])
    expect(network.requests().filter(request => request.includes(HOST))).toEqual([])
  })

  it('goes back to the first screen when the last camera is removed', async () => {
    await openSettings()
    click('Remove Front door')
    click('Remove camera')
    expect(screen.getByLabelText('Paste the code from your camera phone')).toBeDefined()
    expect(localStorage.getItem('perch.viewer.cameras.v2')).toBe('[]')
  })

  it('closes with Escape', async () => {
    await openSettings()
    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' })
    expect(screen.queryByRole('dialog')).toBeNull()
  })

  it('picks the nearest sensitivity', () => {
    expect([0, 0.5, 0.56, 0.79, 0.85, 1].map(value => nearest(value, [0.4, 0.7, 0.9]))).toEqual([0.4, 0.4, 0.7, 0.7, 0.9, 0.9])
  })
})

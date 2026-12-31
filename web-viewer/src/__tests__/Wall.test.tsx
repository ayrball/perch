import { describe, it, expect, vi, beforeEach } from 'vitest'
import { act, fireEvent, render, screen, within } from '@testing-library/react'
import { App } from '../App'
import { STATUS_POLL_MS } from '../lib/cameraLink'
import { saveCameras } from '../lib/cameras'
import { FakePeerConnection, installFakeRtc } from '../test-utils/fakeRtc'
import { makeCamera, makeStatus } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone, type FakePhone } from '../test-utils/network'

const wait = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const tiles = () => screen.getAllByTestId('tile')
const click = (name: string | RegExp) => fireEvent.click(screen.getByRole('button', { name }))

let phones: Record<string, FakePhone>
let network: ReturnType<typeof fakeNetwork>

async function openWall() {
  render(<App />)
  await wait()
}

beforeEach(() => {
  vi.useFakeTimers()
  installFakeRtc()
  phones = {
    '10.0.0.1:8080': fakePhone({ status: makeStatus({ hosts: ['10.0.0.1'] }) }),
    '10.0.0.2:8080': fakePhone({
      token: 'garden-token',
      status: makeStatus({ cameraId: 'cam-2', cameraName: 'Garden', hosts: ['10.0.0.2'] })
    })
  }
  network = fakeNetwork(phones)
  vi.stubGlobal('fetch', network)
  saveCameras([
    makeCamera({ hosts: ['10.0.0.1'] }),
    makeCamera({ id: 'cam-2', name: 'Garden', hosts: ['10.0.0.2'], token: 'garden-token' })
  ])
})

describe('Wall', () => {
  it('shows the warning before video arrives and hides stale motion and person highlights', async () => {
    const phone = phones['10.0.0.1:8080']
    phone.status = { ...phone.status, cameraUnavailable: true, recording: false, motion: true, people: 1 }
    await openWall()
    const tile = within(tiles()[0])
    expect(tile.getByText('Camera unavailable. Not recording.')).toBeDefined()
    expect(tile.getByRole('button', { name: 'Open Front door' })).toBeDefined()
    expect(tiles()[0].className).toBe('tile')
    phone.status = { ...phone.status, cameraUnavailable: false }
    await wait(STATUS_POLL_MS)
    expect(tiles()[0].className).toBe('tile person')
  })

  it('shows every camera live, each with its own token', async () => {
    await openWall()
    expect(tiles().map(tile => tile.textContent)).toEqual([
      expect.stringContaining('Front door'),
      expect.stringContaining('Garden')
    ])
    const offers = network.mock.calls.filter(([url]) => url.endsWith('/api/whep'))
    expect(offers.map(([url, init]) => [url, (init!.headers as Record<string, string>).Authorization])).toEqual([
      ['http://10.0.0.1:8080/api/whep', 'Bearer secret-token'],
      ['http://10.0.0.2:8080/api/whep', 'Bearer garden-token']
    ])
  })

  it('marks a person with a border and words, and motion with words only', async () => {
    phones['10.0.0.1:8080'].status = makeStatus({ hosts: ['10.0.0.1'], people: 1, motion: true })
    phones['10.0.0.2:8080'].status = makeStatus({ cameraId: 'cam-2', cameraName: 'Garden', hosts: ['10.0.0.2'], motion: true })
    await openWall()

    expect(within(tiles()[0]).getByRole('button', { name: 'Open Front door, person now' })).toBeDefined()
    expect(tiles()[0].className).toBe('tile person')
    expect(within(tiles()[1]).getByRole('button', { name: 'Open Garden, motion now' })).toBeDefined()
    expect(tiles()[1].className).toBe('tile')

    phones['10.0.0.1:8080'].status = makeStatus({ hosts: ['10.0.0.1'] })
    await wait(STATUS_POLL_MS)
    expect(within(tiles()[0]).getByText('Front door')).toBeDefined()
    expect(tiles()[0].className).toBe('tile')
  })

  it('says that a camera cannot be reached, and drops its old highlight', async () => {
    phones['10.0.0.1:8080'].status = makeStatus({ hosts: ['10.0.0.1'], people: 1 })
    await openWall()
    delete phones['10.0.0.1:8080']
    await wait(STATUS_POLL_MS * 2)

    expect(within(tiles()[0]).getByText("Front door can't be reached. Still trying.")).toBeDefined()
    expect(tiles()[0].className).toBe('tile')
  })

  it('opens one camera without connecting again, and goes back with Escape', async () => {
    await openWall()
    const [front, garden] = FakePeerConnection.instances

    click('Open Garden')
    await wait()
    expect(tiles()).toHaveLength(1)
    expect(garden.closed).toBe(false)
    expect(front.closed).toBe(true)
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Back' }))

    fireEvent.keyDown(window, { key: 'Escape' })
    await wait()
    expect(tiles()).toHaveLength(2)
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Open Garden' }))
  })
})

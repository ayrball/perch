import { describe, it, expect, vi, beforeEach } from 'vitest'
import { act, fireEvent, render, screen, within } from '@testing-library/react'
import { App } from '../App'
import { DayView } from '../components/DayView'
import { ClipView, MAX_CLIP_BYTES, RECORDING_POLL_MS } from '../components/ClipView'
import { EVENTS_POLL_MS } from '../hooks/useDayEvents'
import { HttpError, PerchClient, type PerchEvent } from '../lib/api'
import { STATUS_POLL_MS } from '../lib/cameraLink'
import { saveCameras, saveMode, STORAGE_KEY } from '../lib/cameras'
import { HIDDEN_GRACE_MS } from '../hooks/usePageInUse'
import { FakePeerConnection, installFakeRtc } from '../test-utils/fakeRtc'
import { jsonResponse, makeCamera, makeEvent, makeStatus } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone, trackObjectUrls, type FakePhone } from '../test-utils/network'

const wait = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const at = (text: string) => new Date(text).getTime()
const NOW = at('2026-12-22T15:00:00')
const FRONT = '10.0.0.1:8080'
const GARDEN = '10.0.0.2:8080'

const click = (name: string | RegExp) => fireEvent.click(screen.getByRole('button', { name }))
const rows = () => (screen.queryAllByRole('listitem') as HTMLElement[]).map(row => row.textContent)
const dialog = () => within(screen.getByRole('dialog'))
const count = (request: string) => network.requests().filter(item => item === request).length

let phones: Record<string, FakePhone>
let network: ReturnType<typeof fakeNetwork>
let urls: ReturnType<typeof trackObjectUrls>

async function openDay() {
  const view = render(<App />)
  await wait()
  await wait()
  return view
}

async function openClip(overrides: Partial<PerchEvent>) {
  phones[FRONT].events = [makeEvent({ id: 7, timestamp: at('2026-12-22T14:00:10'), ...overrides })]
  const view = await openDay()
  click(/Motion/)
  await wait()
  return view
}

const READY: Partial<PerchEvent> = {
  clipState: 'ready',
  clipId: 12,
  clipStart: at('2026-12-22T14:00:00'),
  clipSeconds: 34,
  clipBytes: 11
}

beforeEach(() => {
  vi.useFakeTimers()
  vi.setSystemTime(NOW)
  installFakeRtc()
  urls = trackObjectUrls()
  phones = {
    [FRONT]: fakePhone({ status: makeStatus({ hosts: ['10.0.0.1'] }) }),
    [GARDEN]: fakePhone({ status: makeStatus({ cameraId: 'cam-2', cameraName: 'Garden', hosts: ['10.0.0.2'] }) })
  }
  network = fakeNetwork(phones)
  vi.stubGlobal('fetch', network)
  saveCameras([makeCamera({ hosts: ['10.0.0.1'] }), makeCamera({ id: 'cam-2', name: 'Garden', hosts: ['10.0.0.2'] })])
  saveMode('day')
})

describe('Family clip privacy', () => {
  const token = `g${'a'.repeat(16)}.${'B'.repeat(32)}`
  const backup = { driveFileId: 'owner-file', clipBackedUp: true }

  it('drops the owner list and open player before the new pairing answers', async () => {
    const camera = makeCamera()
    const controlUrl = 'http://phone.local'
    const owner = new PerchClient({ controlUrl, token: camera.token })
    const family = new PerchClient({ controlUrl, token })
    const event = makeEvent({ ...READY, ...backup, clipState: 'drive_only' })
    vi.spyOn(owner, 'getEvents').mockResolvedValue([event])
    let answer!: (events: PerchEvent[]) => void
    vi.spyOn(family, 'getEvents').mockReturnValue(new Promise(resolve => { answer = resolve }))
    const onPlace = vi.fn()
    const day = (client: PerchClient, openKey: string | null) => (
      <DayView
        links={[{
          camera: client === owner ? camera : { ...camera, token },
          status: client === owner ? makeStatus() : makeStatus({ access: 'clips' }),
          connection: 'online', client, whepUrl: null, tunnel: null, applyStatus: vi.fn(),
        }]}
        selectedId={camera.id} onSelect={vi.fn()} onOpenLive={vi.fn()} place={{ pastDay: null, openKey }}
        onPlace={onPlace} news={{}} bar={null} fromLive={false}
      />
    )
    const key = `${camera.id}:${event.id}`
    const view = render(day(owner, null))
    await wait()
    expect(rows()[0]).toContain('0:34')
    view.rerender(day(owner, key))
    expect(dialog().getByRole('link', { name: 'Open in Google Drive' })).toBeDefined()

    view.rerender(day(family, key))
    expect(family.getEvents).toHaveBeenCalled()
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(rows()).toEqual([])
    expect(screen.getByText('Loading')).toBeDefined()
    expect(onPlace).toHaveBeenCalledWith({ pastDay: null, openKey: null })
    view.rerender(day(family, null))
    await act(async () => { answer([makeEvent({ id: event.id })]) })
    expect(rows()).toHaveLength(1)
    expect(rows()[0]).not.toContain('0:34')
    expect(screen.queryByRole('dialog')).toBeNull()
  })

  it.each([undefined, 'live', 'clips'] as const)('removes backup and camera warnings from family status with access %s', async access => {
    const client = new PerchClient({
      token, controlUrl: 'http://phone.local', fetch: async () => jsonResponse(makeStatus({ access, recording: false, cameraUnavailable: true })),
    })
    expect(await client.getStatus()).toMatchObject({ access: access ?? 'live', backup: null, cameraUnavailable: false })
  })

  it('ignores a recording gap for a known family code even without access', async () => {
    const client = new PerchClient({
      token, controlUrl: 'http://phone.local',
      fetch: async () => jsonResponse(makeStatus({ recording: false, recordingGap: true })),
    })
    expect((await client.getStatus()).recordingGap).toBe(false)
  })

  it('limits family codes to live view when legacy status omits access', async () => {
    phones[FRONT].token = token
    saveCameras([makeCamera({ hosts: ['10.0.0.1'], token })])
    saveMode('wall')
    await openDay()
    click('Open Front door')
    await wait()
    expect(screen.getByText('View only')).toBeDefined()
    expect(screen.queryByRole('button', { name: 'Light' })).toBeNull()
    click('Back')
    click('Health')
    expect(screen.getByText('Family camera · view only')).toBeDefined()
    expect(screen.queryByText(/Drive|pending/i)).toBeNull()
    expect(network.requests().some(request => request.includes('/api/events'))).toBe(false)
  })

  it.each(['drive_only', 'deleted', 'recording', 'ready'] as const)(
    'filters older camera events for family codes only (%s)',
    async clipState => {
      const event = makeEvent({ ...READY, ...backup, clipState })
      const config = { controlUrl: 'http://phone.local', fetch: async () => jsonResponse([event]) }
      const family = new PerchClient({ ...config, token })
      const owner = new PerchClient({ ...config, token: 'owner' })
      const expected = clipState === 'ready' || clipState === 'recording'
        ? { ...event, driveFileId: null, clipBackedUp: false }
        : makeEvent({ timestamp: event.timestamp })
      expect(await family.getEvents(NOW, NOW + 1)).toEqual([expected])
      expect(await owner.getEvents(NOW, NOW + 1)).toEqual([event])
    },
  )

  function showGuestClip(source: PerchEvent, client: PerchClient | null = null) {
    const event = { ...source, source, key: 'front:1', cameraId: 'front', cameraName: 'Front door' }
    render(
      <ClipView events={[event]} allEvents={[event]} guest={() => true} openKey={event.key}
        clientFor={() => client} onOpen={vi.fn()} onClose={vi.fn()} />,
    )
  }

  it.each(['drive_only', 'deleted', 'none'] as const)('hides stale %s details without local video', clipState => {
    showGuestClip(makeEvent({ ...READY, ...backup, clipState }))
    expect(dialog().getByText('No clip is available on the camera phone.')).toBeDefined()
    expect(dialog().queryByRole('link')).toBeNull()
    expect(dialog().queryByText(/drive/i)).toBeNull()
  })

  it('hides backup details in camera errors and keeps retry available', async () => {
    const client = new PerchClient({ controlUrl: 'http://phone.local', token })
    vi.spyOn(client, 'getClip').mockRejectedValue(new HttpError(404, 'Only in Google Drive'))
    vi.spyOn(client, 'getEvent').mockResolvedValue(null)
    showGuestClip(makeEvent({ ...READY, ...backup }), client)
    await wait()
    expect(dialog().getByRole('alert').textContent).toBe('Could not load the clip from the camera phone.')
    expect(dialog().getByRole('button', { name: 'Try again' })).toBeDefined()
    expect(dialog().queryByText(/drive/i)).toBeNull()
  })
})

describe('Day', () => {
  it('lists the events of all cameras, newest first', async () => {
    phones[FRONT].events = [
      makeEvent({ id: 1, timestamp: at('2026-12-22T08:00:00'), type: 'FACE_STRANGER' }),
      makeEvent({ id: 2, timestamp: at('2026-12-21T23:59:59') })
    ]
    phones[GARDEN].events = [
      makeEvent({ id: 1, timestamp: at('2026-12-22T09:00:00') }),
      makeEvent({ id: 3, timestamp: at('2026-12-22T07:00:00'), type: 'SYSTEM', title: 'Storage full' })
    ]
    await openDay()

    expect(rows()).toEqual([
      expect.stringMatching(/MotionGarden.*9:00/),
      expect.stringMatching(/PersonFront door.*8:00/),
      expect.stringMatching(/Garden: Storage full.*7:00/)
    ])
    const bars = screen.getAllByTestId('hour')
    expect(bars).toHaveLength(24)
    expect(bars[8].className).toBe('bar person')
    expect(bars[9].className).toBe('bar')
    expect(screen.getByRole('img', { name: /2 events.*People seen/ })).toBeDefined()
  })

  it('filters by kind, and only offers kinds that are there', async () => {
    phones[FRONT].events = [
      makeEvent({ id: 1, timestamp: at('2026-12-22T08:00:00'), type: 'PERSON' }),
      makeEvent({ id: 2, timestamp: at('2026-12-22T09:00:00') }),
      makeEvent({ id: 3, timestamp: at('2026-12-22T10:00:00'), type: 'GREETING', description: 'Hello.' })
    ]
    await openDay()
    const filters = within(screen.getByRole('group', { name: 'Show' }))
    expect(filters.getAllByRole('button').map(button => button.textContent)).toEqual(['All', 'People', 'Motion'])
    fireEvent.click(filters.getByRole('button', { name: 'People' }))
    expect(rows()).toEqual([expect.stringContaining('Person')])

    phones[FRONT].events = [makeEvent({ id: 2, timestamp: at('2026-12-22T09:00:00') })]
    await wait(EVENTS_POLL_MS)
    expect(rows()).toEqual([expect.stringContaining('Motion')])
  })

  it('shows a greeting as a quiet line with nothing to open', async () => {
    phones[FRONT].events = [makeEvent({ timestamp: at('2026-12-22T10:00:00'), type: 'GREETING', description: 'How can I help?' })]
    await openDay()
    const row = screen.getByRole('listitem')
    expect(row.textContent).toContain('Front door said: How can I help?')
    expect(within(row).queryByRole('button')).toBeNull()
  })

  it('plays the words of a visitor in the list, one at a time, and frees them', async () => {
    phones[FRONT].events = [1, 2].map(id =>
      makeEvent({ id, timestamp: at('2026-12-22T10:00:00') + id, type: 'MESSAGE', clipState: 'none' })
    )
    const { unmount } = await openDay()
    fireEvent.click(screen.getAllByRole('button', { name: 'Play message' })[0])
    await wait()
    expect(count(`GET ${FRONT}/api/events/2/audio`)).toBe(1)
    expect(screen.getAllByRole('button', { name: 'Pause message' })).toHaveLength(1)

    click('Play message')
    await wait()
    expect(count(`GET ${FRONT}/api/events/1/audio`)).toBe(1)
    expect(screen.getAllByRole('button', { name: 'Pause message' })).toHaveLength(1)
    expect(urls.open.size).toBe(2)
    unmount()
    expect(urls.open.size).toBe(0)
  })

  it('opens the live view and comes back to the same button', async () => {
    await openDay()
    click('Open live view of Front door')
    await wait()
    expect(document.documentElement.dataset.look).toBe('wall')
    click('Back')
    await wait()
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Open live view of Front door' }))
  })

  it('asks for local days, and only today again', async () => {
    await openDay()
    const ranges = () =>
      network.mock.calls
        .map(([url]) => new URL(url))
        .filter(url => url.host === FRONT && url.pathname === '/api/events')
        .map(url => [Number(url.searchParams.get('from')), Number(url.searchParams.get('to'))])
    const today = [at('2026-12-22T00:00:00'), at('2026-12-23T00:00:00')]
    expect(ranges()).toEqual([today])
    await wait(EVENTS_POLL_MS)
    expect(ranges()).toEqual([today, today])

    network.mockClear()
    click('Previous day')
    await wait(EVENTS_POLL_MS * 3)
    expect(screen.getByText('Yesterday')).toBeDefined()
    expect(ranges()).toEqual([[at('2026-12-21T00:00:00'), at('2026-12-22T00:00:00')]])
  })

  it('does not go into the future', async () => {
    await openDay()
    const next = screen.getByRole('button', { name: 'Next day' })
    expect(next.getAttribute('aria-disabled')).toBe('true')
    fireEvent.click(next)
    expect(screen.getByText('Today')).toBeDefined()
    click('Previous day')
    click('Next day')
    expect(screen.getByText('Today')).toBeDefined()
  })

  it('follows today past midnight', async () => {
    vi.setSystemTime(at('2026-12-22T23:59:55'))
    phones[FRONT].events = [
      makeEvent({ id: 1, timestamp: at('2026-12-22T23:00:00') }),
      makeEvent({ id: 2, timestamp: at('2026-12-23T00:00:01'), type: 'FACE_STRANGER' })
    ]
    await openDay()
    expect(rows()).toEqual([expect.stringContaining('Motion')])
    await wait(EVENTS_POLL_MS)
    expect(rows()).toEqual([expect.stringContaining('Person')])
  })

  it('keeps the other cameras when one is missing, and says which', async () => {
    phones[GARDEN].events = [makeEvent({ timestamp: at('2026-12-22T09:00:00') })]
    delete phones[FRONT]
    await openDay()
    expect(rows()).toEqual([expect.stringContaining('Garden')])
    expect(screen.getByText("Front door can't be reached. Some events may be missing.")).toBeDefined()
  })

  it('does not load the other cameras again when one comes and goes', async () => {
    await openDay()
    const { [GARDEN]: garden } = phones
    delete phones[GARDEN]
    await wait(STATUS_POLL_MS * 2)
    phones[GARDEN] = garden
    await wait(EVENTS_POLL_MS - STATUS_POLL_MS * 2 - 100)
    expect(count(`GET ${FRONT}/api/events`)).toBe(1)
    expect(count(`GET ${GARDEN}/api/events`)).toBeGreaterThan(1)
  })

  it('gives its place at the camera back while the tab is hidden for long', async () => {
    let hidden = false
    const spy = vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden)
    const setHidden = (value: boolean) => {
      hidden = value
      fireEvent(document, new Event('visibilitychange'))
    }
    await openDay()
    const live = () => FakePeerConnection.instances.filter(pc => !pc.closed).length
    expect(live()).toBe(1)
    setHidden(true)
    await wait(HIDDEN_GRACE_MS - 1000)
    expect(live()).toBe(1)
    await wait(1000)
    expect(live()).toBe(0)
    network.mockClear()
    await wait(EVENTS_POLL_MS * 5)
    expect(network.mock.calls.length).toBeLessThanOrEqual(4)
    setHidden(false)
    await wait()
    await wait()
    expect(live()).toBe(1)
    spy.mockRestore()
  })

  it('loads photos with the token, a few at a time, once each, and frees them', async () => {
    phones[FRONT].events = Array.from({ length: 8 }, (_, id) =>
      makeEvent({ id, timestamp: at('2026-12-22T09:00:00') + id, hasSnapshot: true })
    )
    let running = 0
    let most = 0
    const answer = network.getMockImplementation()!
    network.mockImplementation(async (url, init) => {
      if (!url.endsWith('/snapshot')) return answer(url, init)
      most = Math.max(most, ++running)
      await new Promise(resolve => setTimeout(resolve, 5))
      running--
      return answer(url, init)
    })
    const { unmount } = await openDay()
    await wait(EVENTS_POLL_MS * 2)

    expect(most).toBe(3)
    expect(network.requests().filter(request => request.endsWith('/snapshot'))).toHaveLength(8)
    expect(urls.open.size).toBe(8)
    unmount()
    expect(urls.open.size).toBe(0)
  })
})

describe('Clip', () => {
  it('ready: plays from three seconds before the event', async () => {
    await openClip({ ...READY, clipBackedUp: true })
    const video = dialog().getByLabelText<HTMLVideoElement>('Clip')
    Object.defineProperty(video, 'duration', { value: 34 })
    fireEvent.loadedMetadata(video)

    expect(video.currentTime).toBe(7)
    expect(video.play).toHaveBeenCalled()
    expect(dialog().getByText('0:07 / 0:34')).toBeDefined()
    expect(dialog().getByText('Saved to Drive')).toBeDefined()
    const download = dialog().getByRole('link', { name: 'Download' })
    expect(download.getAttribute('download')).toBe('front-door-20261222-140010.mp4')

    fireEvent.play(video)
    expect(dialog().getByRole('button', { name: 'Pause' })).toBeDefined()
    fireEvent.change(dialog().getByRole('slider', { name: 'Position' }), { target: { value: '20' } })
    expect(video.currentTime).toBe(20)
  })

  it('ready: never starts before the clip does', async () => {
    await openClip({ ...READY, clipStart: at('2026-12-22T14:00:09') })
    const video = dialog().getByLabelText<HTMLVideoElement>('Clip')
    fireEvent.loadedMetadata(video)
    expect(video.currentTime).toBe(0)
  })

  it('shows the download progress', async () => {
    let send: (text: string) => void = () => {}
    phones[FRONT].clip = () =>
      new Response(
        new ReadableStream({ start: controller => void (send = text => controller.enqueue(new TextEncoder().encode(text))) }),
        { headers: { 'Content-Length': '10' } }
      )
    await openClip(READY)
    send('12345')
    await wait()
    expect(dialog().getByText('Loading the clip, 50% of 10 B')).toBeDefined()
  })

  it('stops the download when it is closed with Escape', async () => {
    phones[FRONT].clip = () => new Response(new ReadableStream({}), { headers: { 'Content-Length': '10' } })
    await openClip(READY)
    const [, init] = network.mock.calls.find(([url]) => url.endsWith('/video'))!
    expect(init?.signal?.aborted).toBe(false)

    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' })

    expect(screen.queryByRole('dialog')).toBeNull()
    expect(init?.signal?.aborted).toBe(true)
    expect(urls.made()).toBe(0)
  })

  it('frees the clip when another event opens, and when it closes', async () => {
    phones[FRONT].events = [
      makeEvent({ ...READY, id: 1, clipId: 1, timestamp: at('2026-12-22T14:00:00') }),
      makeEvent({ ...READY, id: 2, clipId: 2, timestamp: at('2026-12-22T14:10:00') })
    ]
    await openDay()
    fireEvent.click(screen.getAllByRole('button', { name: /Motion/ })[0])
    await wait()
    const first = [...urls.open]
    expect(first).toHaveLength(1)
    expect(dialog().getByRole('button', { name: 'Next event' }).getAttribute('aria-disabled')).toBe('true')

    fireEvent.click(dialog().getByRole('button', { name: 'Previous event' }))
    await wait()
    expect(urls.open.size).toBe(1)
    expect(urls.open.has(first[0])).toBe(false)
    expect(count(`GET ${FRONT}/api/clips/1/video`)).toBe(1)

    fireEvent.click(dialog().getByRole('button', { name: 'Close' }))
    expect(urls.open.size).toBe(0)
  })

  it('does not load the clip again when the list refreshes', async () => {
    await openClip(READY)
    await wait(EVENTS_POLL_MS * 3)
    expect(count(`GET ${FRONT}/api/clips/12/video`)).toBe(1)
  })

  it('starts again at the right place for another event in the same clip, without a new download', async () => {
    phones[FRONT].events = [
      makeEvent({ ...READY, id: 1, timestamp: at('2026-12-22T14:00:05') }),
      makeEvent({ ...READY, id: 2, timestamp: at('2026-12-22T14:00:25') })
    ]
    await openDay()
    fireEvent.click(screen.getAllByRole('button', { name: /Motion/ })[0])
    await wait()
    const video = () => dialog().getByLabelText<HTMLVideoElement>('Clip')
    fireEvent.loadedMetadata(video())
    expect(video().currentTime).toBe(22)

    fireEvent.click(dialog().getByRole('button', { name: 'Previous event' }))
    await wait()
    fireEvent.loadedMetadata(video())
    expect(video().currentTime).toBe(2)
    expect(count(`GET ${FRONT}/api/clips/12/video`)).toBe(1)
  })

  it('keeps a clip that just became ready while only another camera refreshes', async () => {
    await openClip({ clipState: 'recording' })
    phones[FRONT].events = [{ ...phones[FRONT].events[0], ...READY }]
    await wait(RECORDING_POLL_MS)
    await wait()
    const url = dialog().getByLabelText('Clip').getAttribute('src')

    const answer = network.getMockImplementation()!
    network.mockImplementation((input, init) =>
      input.startsWith(`http://${FRONT}/api/events`) ? Promise.reject(new TypeError('Failed to fetch')) : answer(input, init)
    )
    phones[GARDEN].events = [makeEvent({ id: 50, timestamp: at('2026-12-22T14:30:00') })]
    await wait(EVENTS_POLL_MS * 2)

    expect(screen.getByText('Garden', { selector: '.event-text .muted' })).toBeDefined()
    expect(dialog().getByLabelText('Clip').getAttribute('src')).toBe(url)
    expect(urls.open.size).toBe(1)
    expect(count(`GET ${FRONT}/api/clips/12/video`)).toBe(1)
  })

  it('recording: asks again until the clip is finished, also on a past day', async () => {
    phones[FRONT].events = [makeEvent({ id: 7, timestamp: at('2026-12-21T23:59:50'), clipState: 'recording' })]
    await openDay()
    click('Previous day')
    await wait()
    click(/Motion/)
    expect(dialog().getByText(/still being recorded/)).toBeDefined()

    phones[FRONT].events = [{ ...phones[FRONT].events[0], ...READY, clipStart: at('2026-12-21T23:59:00') }]
    await wait(RECORDING_POLL_MS)
    await wait()
    expect(dialog().getByLabelText('Clip')).toBeDefined()

    network.mockClear()
    await wait(RECORDING_POLL_MS * 3)
    expect(network.requests().filter(request => request.endsWith('/api/events'))).toEqual([])
  })

  it('a list that is older than the answer does not start the clip over', async () => {
    await openClip({ clipState: 'recording' })
    phones[FRONT].events = [makeEvent({ id: 7, timestamp: at('2026-12-22T14:00:10'), ...READY })]
    await wait(RECORDING_POLL_MS)
    await wait()
    expect(dialog().getByLabelText('Clip')).toBeDefined()
    phones[FRONT].events = [makeEvent({ id: 7, timestamp: at('2026-12-22T14:00:10'), clipState: 'recording' })]
    await wait(EVENTS_POLL_MS)
    expect(dialog().getByLabelText('Clip')).toBeDefined()
    expect(count(`GET ${FRONT}/api/clips/12/video`)).toBe(1)
  })

  it('does not load a clip that is too large for the memory of a browser', async () => {
    await openClip({ ...READY, clipBytes: MAX_CLIP_BYTES + 1 })
    expect(dialog().getByText(/too large to play in a browser/)).toBeDefined()
    expect(count(`GET ${FRONT}/api/clips/12/video`)).toBe(0)
  })

  it('drive_only: links to Google Drive', async () => {
    await openClip({ clipState: 'drive_only', clipId: 12, driveFileId: '1AbC_-x', clipBackedUp: true })
    const link = dialog().getByRole('link', { name: 'Open in Google Drive' })
    expect(link.getAttribute('href')).toBe('https://drive.google.com/file/d/1AbC_-x/view')
    expect(count(`GET ${FRONT}/api/clips/12/video`)).toBe(0)
  })

  it('deleted and none: say so', async () => {
    const { unmount } = await openClip({ clipState: 'deleted', clipId: 12 })
    expect(dialog().getByText('This clip was deleted from the phone and from Google Drive.')).toBeDefined()
    expect(dialog().queryByRole('link')).toBeNull()
    unmount()
    await openClip({ clipState: 'none' })
    expect(dialog().getByText('There is no clip of this event.')).toBeDefined()
  })

  it('shows a failed download, asks what became of the clip, and can try again', async () => {
    phones[FRONT].clip = () => jsonResponse({ error: 'Too many downloads' }, 503)
    await openClip(READY)
    expect(dialog().getByRole('alert').textContent).toBe('Too many downloads')

    phones[FRONT].clip = fakePhone().clip
    fireEvent.click(dialog().getByRole('button', { name: 'Try again' }))
    await wait()
    expect(dialog().getByLabelText('Clip')).toBeDefined()
  })

  it('notices that the clip was deleted meanwhile', async () => {
    phones[FRONT].clip = () => {
      phones[FRONT].events = [{ ...phones[FRONT].events[0], clipState: 'deleted' }]
      return jsonResponse({ error: 'Not found' }, 404)
    }
    await openClip(READY)
    await wait()
    expect(dialog().getByText(/was deleted/)).toBeDefined()
  })

  it('keeps the download when this browser cannot play the clip', async () => {
    await openClip(READY)
    fireEvent.error(dialog().getByLabelText('Clip'))
    expect(dialog().getByRole('alert').textContent).toMatch(/can't play the clip/)
    expect(dialog().getByRole('link', { name: 'Download' })).toBeDefined()
  })

  it('does not reopen or download a clip when the only camera is removed and paired again', async () => {
    const camera = makeCamera({ hosts: ['10.0.0.1'] })
    saveCameras([camera])
    await openClip(READY)
    expect(dialog().getByRole('link', { name: 'Download' })).toBeDefined()
    const saved = localStorage.getItem(STORAGE_KEY)
    const update = (oldValue: string | null, newValue: string | null) => act(() => {
      window.dispatchEvent(new StorageEvent('storage', { key: STORAGE_KEY, oldValue, newValue }))
    })
    saveCameras([])
    update(saved, '[]')
    expect(screen.getByText('Add camera')).toBeDefined()
    expect(urls.open.size).toBe(0)
    saveCameras([camera])
    update('[]', saved)
    await wait()
    await wait()
    expect(rows()).toHaveLength(1)
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(count(`GET ${FRONT}/api/clips/12/video`)).toBe(1)
    click(/Motion/)
    await wait()
    expect(count(`GET ${FRONT}/api/clips/12/video`)).toBe(2)
  })

  it('forgets cached events and releases the open clip after a delayed removal of the same pairing', async () => {
    await openClip(READY)
    const download = dialog().getByRole<HTMLAnchorElement>('link', { name: 'Download' }).href
    expect(urls.open.has(download)).toBe(true)
    const oldValue = localStorage.getItem(STORAGE_KEY)!
    const newValue = JSON.stringify([makeCamera({ id: 'cam-2', name: 'Garden', hosts: ['10.0.0.2'] })])
    // The owner pairing is already back in storage when its removal reaches this tab.
    act(() => { window.dispatchEvent(new StorageEvent('storage', { key: STORAGE_KEY, oldValue, newValue })) })
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(rows()).toEqual([])
    expect(urls.open.has(download)).toBe(false)
    await wait()
    await wait()
    expect(rows()).toHaveLength(1)
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(count(`GET ${FRONT}/api/events`)).toBe(2)
    expect(count(`GET ${GARDEN}/api/events`)).toBe(1)
    expect(count(`GET ${FRONT}/api/clips/12/video`)).toBe(1)
  })

  it('keeps a loaded clip when the camera goes offline', async () => {
    await openClip(READY)
    delete phones[FRONT]
    await wait(STATUS_POLL_MS * 3)
    expect(dialog().getByLabelText('Clip')).toBeDefined()
    expect(urls.open.size).toBe(1)
  })
})

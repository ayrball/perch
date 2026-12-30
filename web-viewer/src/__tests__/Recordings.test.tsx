import { beforeEach, expect, it, vi } from 'vitest'
import { act, fireEvent, render, screen } from '@testing-library/react'
import { App } from '../App'
import { STATUS_POLL_MS } from '../lib/cameraLink'
import { saveCameras } from '../lib/cameras'
import { installFakeRtc } from '../test-utils/fakeRtc'
import { jsonResponse, makeCamera, makeStatus } from '../test-utils/fixtures'
import { fakeNetwork, fakePhone, trackObjectUrls } from '../test-utils/network'

const wait = () => act(() => vi.advanceTimersByTimeAsync(0))
const click = (name: string | RegExp) => fireEvent.click(screen.getByRole('button', { name }))
const escape = () => fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' })
const row = (clipId: number) => ({
  clipId, clipStart: 1_800_000_000_000 + clipId * 1000,
  clipBytes: 11, clipSeconds: 12, clipState: 'ready',
  recovered: true, driveFileId: null, clipBackedUp: false,
})
const catalog = vi.fn((_url: URL, _init: RequestInit): Response | Promise<Response> =>
  jsonResponse({ items: [row(12)], nextBefore: null }))
let phone: ReturnType<typeof fakePhone>
let network: ReturnType<typeof fakeNetwork>
let urls: ReturnType<typeof trackObjectUrls>

beforeEach(() => {
  vi.useFakeTimers()
  installFakeRtc()
  urls = trackObjectUrls()
  catalog.mockReset()
  phone = fakePhone()
  network = fakeNetwork({ '192.168.1.50:8080': phone })
  vi.stubGlobal('fetch', async (input: string, init: RequestInit = {}) => {
    const url = new URL(input)
    return url.pathname === '/api/recordings' ? catalog(url, init) : network(input, init)
  })
})

async function settings() {
  saveCameras([makeCamera({ token: phone.token })])
  render(<App />)
  await wait()
  click('Settings')
  await wait()
}

async function library() {
  await settings()
  expect(catalog).not.toHaveBeenCalled()
  click('Recordings')
  await wait()
}

it('plays and releases an owner recording without querying alerts', async () => {
  await library()
  expect(screen.getByText(/Recovered/)).toBeDefined()
  click(/11 B/)
  await wait()
  expect(screen.getByLabelText('Clip')).toBeDefined()
  expect(screen.getByRole('link', { name: /Download/ }).getAttribute('href')).toMatch(/^blob:/)
  expect(network.requests()).toContain('GET 192.168.1.50:8080/api/clips/12/video')
  expect(urls.open.size).toBe(1)
  escape()
  expect(urls.open.size).toBe(0)
  expect(screen.getByText(/Recovered/)).toBeDefined()
  escape()
  expect(screen.getByRole('heading', { name: 'Settings' })).toBeDefined()
})

it('shows the owner notice and playback warning only for private local recordings', async () => {
  catalog.mockReturnValueOnce(jsonResponse({
    items: [{ ...row(13), clipBytes: 13, privateLocal: true }, row(12)], nextBefore: null,
  }))
  await library()
  const notice = 'Owner only · No automatic Drive backup'
  const warning = 'Perch could not confirm why this clip was saved. Playback may be incomplete.'
  const button = screen.getByRole('button', { name: /13 B/ })
  expect(screen.getByText(notice).closest('button')).toBe(button)
  expect(screen.getByText(warning).closest('button')).toBe(button)
  expect(screen.getByRole('button', { name: /11 B · On camera · Recovered$/ })).toBeDefined()
})

it('keeps the initial page stable when a newer recording arrives', async () => {
  catalog.mockReturnValueOnce(jsonResponse({ items: [row(20)], nextBefore: 20 }))
  await library()
  click('Older')
  await wait()
  click('Newer')
  await wait()
  expect(catalog.mock.calls.map(([url]) => url.searchParams.get('before'))).toEqual([null, '20', '21'])
  click('Refresh')
  await wait()
  expect(catalog.mock.calls[3][0].searchParams.has('before')).toBe(false)
})

it('keeps the owner library out of family settings even with clip access', async () => {
  phone.status = makeStatus({ access: 'clips' })
  phone.token = 'g' + 'a'.repeat(16) + '.' + 'b'.repeat(32)
  await settings()
  expect(screen.getByText('Live view and recorded events')).toBeDefined()
  expect(screen.queryByRole('button', { name: 'Recordings' })).toBeNull()
  expect(catalog).not.toHaveBeenCalled()
})

it('cancels the list request when the owner leaves', async () => {
  catalog.mockImplementationOnce(() => new Promise<Response>(() => {}))
  await library()
  const signal = catalog.mock.calls[0][1].signal
  expect(signal?.aborted).toBe(false)
  escape()
  expect(signal?.aborted).toBe(true)
})

it('never looks up an unrelated event when a file expires', async () => {
  phone.clip = () => jsonResponse({ error: 'Gone' }, 404)
  await library()
  network.mockClear()
  click(/11 B/)
  await wait()
  expect(network.requests()).toContain('GET 192.168.1.50:8080/api/clips/12/video')
  expect(network.requests().some(path => path.endsWith('/api/events'))).toBe(false)
  expect(urls.open.size).toBe(0)
})

it('opens the Drive link without requesting local video', async () => {
  catalog.mockReturnValueOnce(jsonResponse({ items: [{
    ...row(4), clipState: 'drive_only', clipBackedUp: true, driveFileId: 'clip-4',
  }], nextBefore: null }))
  await library()
  click(/11 B/)
  await wait()
  expect(screen.getByRole('link', { name: /Google Drive/ }).getAttribute('href'))
    .toBe('https://drive.google.com/file/d/clip-4/view')
  expect(network.requests().some(path => path.endsWith('/video'))).toBe(false)
})

it('removes the open download when status changes to family access', async () => {
  await library()
  click(/11 B/)
  await wait()
  expect(urls.open.size).toBe(1)
  phone.status = makeStatus({ access: 'clips' })
  await act(() => vi.advanceTimersByTimeAsync(STATUS_POLL_MS))
  expect(screen.queryByRole('link', { name: /Download/ })).toBeNull()
  expect(screen.queryByRole('button', { name: 'Recordings' })).toBeNull()
  expect(urls.open.size).toBe(0)
})

it('explains older camera versions and accepts a retry', async () => {
  catalog.mockReturnValueOnce(jsonResponse({ error: 'Missing' }, 404))
  await library()
  expect(screen.getByRole('alert').textContent).toMatch(/Update/)
  click('Try again')
  await wait()
  expect(screen.getByText(/Recovered/)).toBeDefined()
})

it('aborts an obsolete refresh without letting its result replace the current list', async () => {
  let finish!: (value: Response) => void
  catalog.mockImplementationOnce(() => new Promise<Response>(resolve => { finish = resolve }))
  await library()
  click('Refresh')
  await wait()
  expect(catalog.mock.calls[0][1].signal?.aborted).toBe(true)
  finish(jsonResponse({ items: [], nextBefore: null }))
  await wait()
  expect(screen.getByText(/Recovered/)).toBeDefined()
})

it('keeps a pairing draft and a refused camera change while the library is open', async () => {
  await settings()
  click(/Add another camera/)
  const label = 'Paste the code from your camera phone'
  fireEvent.change(screen.getByLabelText(label), { target: { value: 'unfinished' } })
  phone.refuseSettings = 400
  fireEvent.click(screen.getByRole('switch', { name: 'Record sound' }))
  click('Recordings')
  await wait()
  expect(screen.getByRole('dialog').getAttribute('aria-labelledby')).toBe('recordings-title')
  expect(screen.queryByRole('alert')).toBeNull()
  escape()
  expect(screen.getByRole('alert').textContent).toBe('Not saved. Invalid value')
  expect(screen.getByLabelText<HTMLInputElement>(label).value).toBe('unfinished')
  expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Recordings' }))
})

it('explains the wait when a camera rate limits the library', async () => {
  catalog.mockReturnValueOnce(jsonResponse({}, 429))
  await library()
  expect(screen.getByRole('alert').textContent).toMatch(/minute/i)
  expect(catalog).toHaveBeenCalledOnce()
})

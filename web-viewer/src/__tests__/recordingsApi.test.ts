import { describe, expect, it, vi } from 'vitest'
import { HttpError, MAX_CLIP_BYTES, PerchClient, type RecordingEntry, type RecordingPage } from '../lib/api'
import { jsonResponse } from '../test-utils/fixtures'

const controlUrl = 'http://phone.local:8080'
const ready: RecordingEntry = {
  clipId: 9, clipStart: 1000, clipBytes: 0, clipSeconds: 0, clipState: 'ready',
  clipBackedUp: false, recovered: false, privateLocal: false, driveFileId: null,
}
const drive: RecordingEntry = {
  ...ready, clipId: 7, clipBytes: 123, clipSeconds: 10, clipState: 'drive_only',
  clipBackedUp: true, recovered: true, driveFileId: 'aZ_0-1',
}

function client(body: unknown, token = 'owner') {
  const fetch = vi.fn(async () => jsonResponse(body))
  return { api: new PerchClient({ controlUrl, token, fetch }), fetch }
}

describe('owner recordings', () => {
  it('requests 50 rows and uses the last clip ID for the next page', async () => {
    const page: RecordingPage = { items: [ready, drive], nextBefore: 7 }
    const { api, fetch } = client(page)
    await expect(api.getRecordings(null)).resolves.toEqual(page)
    expect(fetch).toHaveBeenCalledWith(controlUrl + '/api/recordings?limit=50', expect.objectContaining({
      method: 'GET', headers: { Authorization: 'Bearer owner' },
    }))
    const end = { items: [], nextBefore: null }
    fetch.mockResolvedValueOnce(jsonResponse(end))
    await expect(api.getRecordings(7)).resolves.toEqual(end)
    expect(fetch).toHaveBeenLastCalledWith(controlUrl + '/api/recordings?limit=50&before=7', expect.anything())
  })

  it('defaults missing privateLocal to false and accepts private recovered clips', async () => {
    const { privateLocal: _, ...legacy } = { ...ready, recovered: true }
    const privateClip = { ...legacy, clipId: 8, privateLocal: true }
    const { api } = client({ items: [legacy, privateClip, drive], nextBefore: null })
    await expect(api.getRecordings(null)).resolves.toEqual({
      items: [{ ...legacy, privateLocal: false }, privateClip, drive], nextBefore: null,
    })
  })

  it('rejects invalid privateLocal values and inconsistent private clips', async () => {
    const local = { ...ready, recovered: true, privateLocal: true }
    for (const item of [
      ...[null, 0, 1, 'true', 'false', {}, []].map(privateLocal => ({ ...local, privateLocal })),
      { ...local, recovered: false },
      { ...local, clipBackedUp: true, driveFileId: 'clip-9' },
      { ...drive, privateLocal: true },
    ]) {
      const page = { items: [{ ...ready, clipId: 10 }, item], nextBefore: null }
      await expect(client(page).api.getRecordings(null)).rejects.toBeInstanceOf(HttpError)
    }
  })

  it('accepts 50 rows and rejects 51', async () => {
    const items = Array.from({ length: 51 }, (_, i) => ({ ...ready, clipId: 51 - i }))
    const page = { items: items.slice(1), nextBefore: 1 }
    await expect(client(page).api.getRecordings(null)).resolves.toEqual(page)
    await expect(client({ items, nextBefore: 1 }).api.getRecordings(null)).rejects.toBeInstanceOf(HttpError)
  })

  it('rejects missing fields, overlapping pages, unordered IDs and invalid cursors', async () => {
    for (const page of [
      { items: [] }, { items: {}, nextBefore: null }, { items: [], nextBefore: 9 },
      { items: [ready, null], nextBefore: null }, { items: [ready, ready], nextBefore: null },
      { items: [drive, ready], nextBefore: null }, { items: [ready, drive], nextBefore: 9 },
      { items: [ready], nextBefore: '9' },
    ]) {
      await expect(client(page).api.getRecordings(null)).rejects.toBeInstanceOf(HttpError)
    }
    const { api } = client({ items: [ready], nextBefore: null })
    await expect(api.getRecordings(9)).rejects.toBeInstanceOf(HttpError)
    await expect(api.getRecordings(8)).rejects.toBeInstanceOf(HttpError)
  })

  it('rejects a whole page for one malformed row', async () => {
    for (const change of [
      { clipId: 0 }, { clipStart: 0 }, { clipBytes: -1 }, { clipSeconds: 0.5 },
      { clipStart: Number.MAX_SAFE_INTEGER + 1 }, { clipState: 'deleted' },
      { recovered: 'false' }, { clipBackedUp: 1 }, { clipBackedUp: false },
      { driveFileId: undefined }, { driveFileId: '../file' }, { driveFileId: 'a'.repeat(201) },
      { driveFileId: null }, { driveFileId: null, clipBackedUp: false },
    ]) {
      const page = { items: [ready, { ...drive, ...change }], nextBefore: null }
      await expect(client(page).api.getRecordings(null)).rejects.toBeInstanceOf(HttpError)
    }
  })

  it('blocks family guest codes before sending a request', async () => {
    const { api, fetch } = client(null, 'g0123456789abcdef.' + 'A'.repeat(32))
    await expect(api.getRecordings(null)).rejects.toMatchObject({ status: 403 })
    expect(fetch).not.toHaveBeenCalled()
  })

  it('skips cancelled requests and invalid input cursors', async () => {
    const { api, fetch } = client(null)
    const controller = new AbortController()
    controller.abort()
    await expect(api.getRecordings(null, controller.signal)).rejects.toMatchObject({ name: 'AbortError' })
    for (const before of [0, -1, 1.5, NaN, Number.MAX_SAFE_INTEGER + 1]) {
      await expect(api.getRecordings(before)).rejects.toBeInstanceOf(RangeError)
    }
    expect(fetch).not.toHaveBeenCalled()
  })

  it('cancels an active recordings request', async () => {
    const controller = new AbortController()
    const aborted = vi.fn()
    const api = new PerchClient({
      controlUrl, token: 'owner',
      fetch: (_url: string, init?: RequestInit) => new Promise<Response>((_, reject) => {
        init?.signal?.addEventListener('abort', () => {
          aborted()
          reject(new DOMException('Aborted', 'AbortError'))
        })
      }),
    })
    const pending = api.getRecordings(null, controller.signal)
    controller.abort()
    await expect(pending).rejects.toMatchObject({ name: 'AbortError' })
    expect(aborted).toHaveBeenCalledOnce()
  })
})

describe('video download limit', () => {
  it.each([MAX_CLIP_BYTES + 1, null, 1])('stops oversized video with declared size %s', async length => {
    expect(MAX_CLIP_BYTES).toBe(300 * 1024 * 1024)
    const cancel = vi.fn()
    const aborted = vi.fn()
    const progress = vi.fn()
    // Simulate the boundary without allocating a full clip.
    const first = Object.defineProperty(new Uint8Array(1), 'byteLength', { value: MAX_CLIP_BYTES })
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(first)
        controller.enqueue(new Uint8Array(1))
      },
      cancel,
    })
    const api = new PerchClient({
      controlUrl, token: 'owner',
      fetch: async (_url: string, init?: RequestInit) => {
        init?.signal?.addEventListener('abort', aborted)
        return new Response(body, { headers: length === null ? {} : { 'Content-Length': String(length) } })
      },
    })
    await expect(api.getClip(9, new AbortController().signal, progress)).rejects.toThrow('too large')
    expect(aborted).toHaveBeenCalledOnce()
    expect(cancel).toHaveBeenCalledOnce()
    expect(progress.mock.calls).toEqual(length === MAX_CLIP_BYTES + 1 ? [] : [[MAX_CLIP_BYTES, length]])
  })
})

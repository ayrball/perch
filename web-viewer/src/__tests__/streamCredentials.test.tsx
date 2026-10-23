import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, act, renderHook } from '@testing-library/react'
import { App } from '../App'
import { EventFeed } from '../components/EventFeed'
import { LivePlayer } from '../components/LivePlayer'
import { useWhepStream } from '../hooks/useWhepStream'
import { STORAGE_KEY, loadConfig, saveConfig } from '../lib/config'
import type { EventType } from '../lib/api'
import { whepConnect, whepDisconnect, WhepAuthError } from '../lib/whep'
import { makeEvent } from '../test-utils/fixtures'
import { FakePeerConnection, asPeerConnection, installFakeRtc, whepFetchMock } from '../test-utils/fakeRtc'
import { phoneFetch, stored } from '../test-utils/phone'

const WHEP = 'http://192.168.1.100:8889/perch/whep'
const BASIC = `Basic ${btoa('viewer:secret')}`

type Call = [string, RequestInit | undefined]
const calls = (mock: ReturnType<typeof vi.fn>) => mock.mock.calls as unknown as Call[]
const authOf = (call: Call) => (call[1]?.headers as Record<string, string> | undefined)?.Authorization

beforeEach(() => {
  installFakeRtc()
})

describe('WHEP credentials', () => {
  it('sends Authorization on the POST and on the session DELETE', async () => {
    const fetchMock = whepFetchMock()
    vi.stubGlobal('fetch', fetchMock)

    const session = await whepConnect(asPeerConnection(new FakePeerConnection()), WHEP, { authorization: BASIC })
    await whepDisconnect(session.resourceUrl ?? '', BASIC)

    const [post, del] = calls(fetchMock)
    expect(authOf(post)).toBe(BASIC)
    expect((post[1]?.headers as Record<string, string>)['Content-Type']).toBe('application/sdp')
    expect(del[1]?.method).toBe('DELETE')
    expect(authOf(del)).toBe(BASIC)
  })

  it('sends no Authorization header without credentials, and never puts them in the URL', async () => {
    const fetchMock = whepFetchMock()
    vi.stubGlobal('fetch', fetchMock)

    await whepConnect(asPeerConnection(new FakePeerConnection()), WHEP)

    expect(authOf(calls(fetchMock)[0])).toBeUndefined()
    expect(calls(fetchMock)[0][0]).toBe(WHEP)
  })

  it('reports 401 and 403 with a specific message', async () => {
    for (const status of [401, 403]) {
      vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status })))
      const error = await whepConnect(asPeerConnection(new FakePeerConnection()), WHEP).catch((e: unknown) => e)
      expect(error).toBeInstanceOf(WhepAuthError)
      expect((error as Error).message).toBe(
        `The stream server rejected the credentials (HTTP ${status}). Check Stream credentials in Settings.`
      )
    }
  })

  it('shows the auth message in the player and backs off instead of hammering', async () => {
    vi.useFakeTimers()
    const fetchMock = vi.fn(async () => new Response('', { status: 401 }))
    vi.stubGlobal('fetch', fetchMock)
    render(<LivePlayer whepUrl={WHEP} streamAuth="wrong" status={null} connection="connecting" />)
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })

    expect(screen.getByText(/rejected the credentials \(HTTP 401\)\. Check Stream credentials in Settings\./)).toBeDefined()
    expect(fetchMock).toHaveBeenCalledTimes(1)
    await act(async () => {
      await vi.advanceTimersByTimeAsync(900)
    })
    expect(fetchMock).toHaveBeenCalledTimes(1)
    await act(async () => {
      await vi.advanceTimersByTimeAsync(200)
    })
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })

  it('uses the credentials for the hook POST, the pagehide DELETE and the unmount DELETE', async () => {
    vi.useFakeTimers()
    const fetchMock = whepFetchMock()
    vi.stubGlobal('fetch', fetchMock)
    const first = renderHook(() => useWhepStream(WHEP, 'viewer:secret'))
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(authOf(calls(fetchMock)[0])).toBe(BASIC)

    act(() => {
      window.dispatchEvent(new Event('pagehide'))
    })
    const pagehide = calls(fetchMock).find(([, init]) => init?.method === 'DELETE')
    expect(pagehide && authOf(pagehide)).toBe(BASIC)
    expect(pagehide?.[1]).toEqual(expect.objectContaining({ keepalive: true }))
    first.unmount()

    fetchMock.mockClear()
    const second = renderHook(() => useWhepStream(WHEP, 'tok'))
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    second.unmount()
    const deletes = calls(fetchMock).filter(([, init]) => init?.method === 'DELETE')
    expect(deletes.map(authOf)).toEqual(['Bearer tok'])
  })
})

describe('stream credential persistence', () => {
  function memory(initial: Record<string, string> = {}) {
    const data = { ...initial }
    return {
      data,
      getItem: (key: string) => data[key] ?? null,
      setItem: (key: string, value: string) => {
        data[key] = value
      }
    }
  }
  const saved = { ...stored, streamAuth: 'viewer:secret' }
  const none = { search: '', hash: '' }

  it('round-trips with the other settings, trimmed', () => {
    const storage = memory()
    expect(saveConfig({ ...saved, streamAuth: ' viewer:secret ' }, storage)).toBe(true)
    expect(loadConfig(storage, none).config).toEqual(saved)
  })

  it('reports a failed save like the token does', () => {
    const throwing = {
      getItem: () => null,
      setItem: () => {
        throw new Error('quota')
      }
    }
    expect(saveConfig(saved, throwing)).toBe(false)
  })

  it('drops the credential when a link points the stream at another origin', () => {
    const storage = memory({ [STORAGE_KEY]: JSON.stringify(saved) })

    const other = loadConfig(storage, { search: '?whep=http://evil.example/perch/whep', hash: '' })
    expect(other.config).toEqual(saved)
    expect(other.prefill).toEqual({ ...saved, whepUrl: 'http://evil.example/perch/whep', streamAuth: '' })

    const portChange = loadConfig(storage, { search: '?whep=http://192.168.1.100:9999/perch/whep', hash: '' })
    expect(portChange.prefill?.streamAuth).toBe('')
  })

  it('keeps the credential when only the path of the same origin changes, but still confirms', () => {
    const storage = memory({ [STORAGE_KEY]: JSON.stringify(saved) })

    const loaded = loadConfig(storage, { search: '?whep=http://192.168.1.100:8889/other/whep', hash: '' })

    expect(loaded.prefill).toEqual({ ...saved, whepUrl: 'http://192.168.1.100:8889/other/whep' })
  })

  it('never reads credentials from the URL', () => {
    const loaded = loadConfig(memory(), { search: '?streamAuth=a:b&whep=http://nas:8889/perch/whep', hash: '' })
    expect(loaded.prefill?.streamAuth).toBe('')
  })
})

describe('Settings dialog stream credentials', () => {
  it('has a masked field with helper text and saves the value', async () => {
    vi.stubGlobal('fetch', phoneFetch())
    render(<App />)

    const field = screen.getByLabelText('Stream credentials (optional)') as HTMLInputElement
    expect(field.type).toBe('password')
    expect(screen.getByText(/Only if your MediaMTX server requires them\. Use user:password/)).toBeDefined()

    fireEvent.change(screen.getByLabelText('Phone control URL'), { target: { value: stored.controlUrl } })
    fireEvent.change(screen.getByLabelText('Access token'), { target: { value: stored.token } })
    fireEvent.change(field, { target: { value: 'viewer:secret' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))

    await screen.findByText('SYSTEM ONLINE')
    expect(JSON.parse(localStorage.getItem(STORAGE_KEY) ?? '{}').streamAuth).toBe('viewer:secret')
  })

  it('prefills the saved credential when reopened', async () => {
    localStorage.setItem(STORAGE_KEY, JSON.stringify({ ...stored, streamAuth: 'tok' }))
    vi.stubGlobal('fetch', phoneFetch())
    render(<App />)
    await screen.findByText('SYSTEM ONLINE')

    fireEvent.click(screen.getByRole('button', { name: 'Settings' }))

    expect((screen.getByLabelText('Stream credentials (optional)') as HTMLInputElement).value).toBe('tok')
  })
})

describe('SYSTEM events', () => {
  const system = makeEvent({ id: 7, type: 'SYSTEM', title: 'Storage full', confidence: 0 })
  const motion = makeEvent({ id: 8, type: 'MOTION', title: 'Motion Detected' })

  it('shows under All with no confidence chip, and only under All', () => {
    render(<EventFeed events={[system, motion]} connection="online" />)

    expect(screen.getByText('Storage full')).toBeDefined()
    expect(screen.getAllByText(/Confidence:/)).toHaveLength(1)

    fireEvent.click(screen.getByRole('button', { name: 'People' }))
    expect(screen.queryByText('Storage full')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Motion' }))
    expect(screen.queryByText('Storage full')).toBeNull()
  })

  it('hides the chip even if a confidence is sent, and unknown types still fall back', () => {
    const odd = makeEvent({ id: 9, type: 'MYSTERY' as EventType, title: 'Something new' })
    render(<EventFeed events={[{ ...system, confidence: 0.9 }, odd]} connection="online" />)

    expect(screen.getByText('Something new')).toBeDefined()
    expect(screen.getAllByText(/Confidence:/)).toHaveLength(1)
  })
})

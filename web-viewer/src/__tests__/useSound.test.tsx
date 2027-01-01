import { describe, it, expect, vi, beforeEach } from 'vitest'
import { act, renderHook } from '@testing-library/react'
import { canTalk, useSound } from '../hooks/useSound'
import { FakePeerConnection, installFakeRtc, whepFetchMock } from '../test-utils/fakeRtc'

const URL_ = 'http://10.0.0.1:8080/api/whep'
const flush = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const pcs = () => FakePeerConnection.instances
const open = () => pcs().filter(pc => !pc.closed).length

class FakeTrack {
  stopped = false
  onended: (() => void) | null = null
  stop() {
    this.stopped = true
  }
}

let tracks: FakeTrack[]
let getUserMedia: ReturnType<typeof vi.fn>

const start = (props = { url: URL_ as string | null, canHear: true }) =>
  renderHook(({ url, canHear }) => useSound(url, 'token', canHear), { initialProps: props })

beforeEach(() => {
  vi.useFakeTimers()
  installFakeRtc()
  vi.stubGlobal('fetch', whepFetchMock())
  tracks = []
  getUserMedia = vi.fn(async () => {
    const track = new FakeTrack()
    tracks.push(track)
    return { getAudioTracks: () => [track] }
  })
  vi.stubGlobal('navigator', Object.assign(Object.create(navigator), { mediaDevices: { getUserMedia } }))
})

describe('useSound', () => {
  it('has no connection until somebody listens, and closes it afterwards', async () => {
    const { result } = start()
    await flush()
    expect(pcs()).toHaveLength(0)

    act(() => result.current.setListening(true))
    await flush()
    expect(pcs()[0].transceivers).toEqual([{ kind: 'audio', direction: 'sendrecv' }])
    expect(getUserMedia).not.toHaveBeenCalled()

    act(() => result.current.setListening(false))
    expect(open()).toBe(0)
  })

  it('has the microphone on only while talking', async () => {
    const { result } = start()
    act(() => void result.current.startTalking())
    expect(result.current.talk).toBe('connecting')
    await flush()
    act(() => pcs()[0].simulateState('connected'))
    expect(result.current.talk).toBe('on')
    expect(pcs()[0].sent.slice(-1)[0]).toBe(tracks[0])

    act(() => result.current.stopTalking())
    expect(result.current.talk).toBe('off')
    expect(tracks[0].stopped).toBe(true)
    expect(open()).toBe(0)
  })

  it('keeps listening after talking, without the microphone', async () => {
    const { result } = start()
    act(() => result.current.setListening(true))
    await flush()
    act(() => void result.current.startTalking())
    await flush()
    act(() => result.current.stopTalking())
    await flush()
    expect(open()).toBe(1)
    expect(pcs()).toHaveLength(1)
    expect(pcs()[0].sent.slice(-1)[0]).toBeNull()
  })

  it('turns off a microphone that starts after the button was released', async () => {
    let give = () => {}
    const track = new FakeTrack()
    getUserMedia.mockImplementation(() => new Promise(resolve => (give = () => resolve({ getAudioTracks: () => [track] }))))
    const { result } = start()
    act(() => void result.current.startTalking())
    await flush()
    act(() => result.current.stopTalking())
    give()
    await flush()
    expect(track.stopped).toBe(true)
    expect(result.current.talk).toBe('off')
    expect(open()).toBe(0)
  })

  it('says why the microphone did not start', async () => {
    getUserMedia.mockRejectedValue(new DOMException('no', 'NotAllowedError'))
    const { result } = start()
    act(() => void result.current.startTalking())
    await flush()
    expect(result.current.error).toBe('This browser does not let the page use the microphone.')
    expect(result.current.talk).toBe('off')
  })

  it('uses the microphone again on a new connection', async () => {
    const { result } = start()
    act(() => void result.current.startTalking())
    await flush()
    act(() => pcs()[0].simulateState('failed'))
    await flush(1001)
    expect(pcs()[1].sent.slice(-1)[0]).toBe(tracks[0])
    expect(tracks[0].stopped).toBe(false)
  })

  it.each(['hidden', 'pagehide', 'unmount', 'offline'])('ends everything: %s', async reason => {
    const { result, unmount, rerender } = start()
    act(() => result.current.setListening(true))
    act(() => void result.current.startTalking())
    await flush()
    if (reason === 'hidden') {
      vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
      act(() => void document.dispatchEvent(new Event('visibilitychange')))
    }
    if (reason === 'pagehide') act(() => void window.dispatchEvent(new Event('pagehide')))
    if (reason === 'unmount') unmount()
    if (reason === 'offline') rerender({ url: null, canHear: true })
    await flush(20_000)
    expect(open()).toBe(0)
    expect(tracks.every(track => track.stopped)).toBe(true)
  })

  it('ends talk immediately without sending the old code on cleanup or resuming on the same URL', async () => {
    const route = new AbortController()
    const send = whepFetchMock()
    vi.stubGlobal('fetch', send)
    const { result, rerender } = renderHook(signal => useSound(URL_, 'token', true, null, signal), {
      initialProps: route.signal,
    })
    act(() => void result.current.startTalking())
    await flush()
    expect(send).toHaveBeenCalledTimes(1)
    act(() => {
      route.abort()
      expect(tracks[0].stopped).toBe(true)
      expect(open()).toBe(0)
    })
    rerender(new AbortController().signal)
    await flush(20_000)
    expect(result.current.talk).toBe('off')
    expect(send).toHaveBeenCalledTimes(1)
    act(() => void result.current.startTalking())
    await flush()
    expect(send.mock.calls.map(([, init]) => init?.method)).toEqual(['POST', 'POST'])
  })

  it('stops listening when the camera turns its sound off', async () => {
    const { result, rerender } = start()
    act(() => result.current.setListening(true))
    await flush()
    rerender({ url: URL_, canHear: false })
    expect(result.current.listening).toBe(false)
    expect(open()).toBe(0)
  })
})

describe('canTalk', () => {
  it('needs a secure page and a microphone interface', () => {
    vi.stubGlobal('isSecureContext', true)
    expect(canTalk()).toBe(true)
    vi.stubGlobal('isSecureContext', false)
    expect(canTalk()).toBe(false)
    vi.stubGlobal('isSecureContext', true)
    vi.stubGlobal('navigator', {})
    expect(canTalk()).toBe(false)
  })
})

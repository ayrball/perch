// @vitest-environment-options {"url":"https://perch.example/"}
import { StrictMode } from 'react'
import { act, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { App } from '../App'
import { openTunnel } from '../lib/tunnel'
import { viewerTicket } from '../lib/account'
import { awayKeys } from '../lib/awayKeys'
import { saveCameras } from '../lib/cameras'
import { makeCamera } from '../test-utils/fixtures'

const sdk = vi.hoisted(() => ({
  options: vi.fn(),
  callback: vi.fn(),
  login: vi.fn(async () => {}),
  logout: vi.fn(async () => {}),
  token: vi.fn(async () => 'test-access'),
}))
vi.mock('@auth0/auth0-spa-js', () => ({
  Auth0Client: class {
    constructor(options: unknown) { sdk.options(options) }
    handleRedirectCallback = sdk.callback
    loginWithRedirect = sdk.login
    checkSession = async () => {}
    getTokenSilently = sdk.token
    logout = sdk.logout
    isAuthenticated = async () => true
  },
}))

const service = 'https://perch.example'
const accountId = 'a'.repeat(64)
const room = 'b'.repeat(64)
const ticket = accountId + '.12345678-1234-1234-1234-123456789abc'
const answer = () => Response.json({ ticket, expiresAt: Date.now() + 30000 }, { status: 201 })
const network = vi.fn(async (url: string, _init: RequestInit) =>
  url === service + '/v1/account' ? Response.json({ accountId }) : answer())

beforeEach(() => {
  vi.stubEnv('VITE_PERCH_ACCESS_MODE', 'public')
  vi.stubEnv('VITE_AUTH0_DOMAIN', 'login.example')
  vi.stubEnv('VITE_AUTH0_AUDIENCE', 'https://api.example')
  vi.stubEnv('VITE_AUTH0_CLIENT_ID', 'example')
  vi.stubGlobal('fetch', network)
  vi.clearAllMocks()
})
afterEach(() => vi.unstubAllEnvs())

describe('Hosted accounts', () => {
  it('blocks incomplete configuration before pairing or loading the SDK', () => {
    vi.stubEnv('VITE_AUTH0_CLIENT_ID', '')
    render(<App />)
    expect(screen.getByRole('alert').textContent).toContain('Auth0 settings')
    expect(sdk.options).not.toHaveBeenCalled()
    expect(network).not.toHaveBeenCalled()
  })

  it('rejects other services before requesting any access token', async () => {
    for (const address of ['http://perch.example', service + ':8443', service + '.invalid', service + '/path', service + '@other.example']) {
      await expect(viewerTicket(address, room, new AbortController().signal)).rejects.toThrow('Wrong service')
    }
    expect(sdk.token).not.toHaveBeenCalled()
    expect(network).not.toHaveBeenCalled()
  })

  it('redeems one callback, isolates private cameras and sends a viewer ticket only as a subprotocol', async () => {
    history.replaceState(null, '', '/?code=sample&state=sample')
    saveCameras([makeCamera()])
    render(<StrictMode><App /></StrictMode>)
    const signOut = await screen.findByRole('button', { name: 'Sign out' })
    expect(screen.getByText('Add camera')).toBeDefined()
    expect(location.search).toBe('')
    expect(sdk.callback).toHaveBeenCalledOnce()
    expect(sdk.options).toHaveBeenCalledWith(expect.objectContaining({
      cacheLocation: 'memory',
      authorizationParams: { audience: 'https://api.example', scope: 'perch:connect', redirect_uri: service + '/' },
    }))
    const socket = vi.fn()
    vi.stubGlobal('WebSocket', class {
      constructor(url: string, protocols: string[]) { socket(url, protocols) }
      close() {}
    })
    const keys = await awayKeys('example-pairing')
    const abort = new AbortController()
    const opening = openTunnel(service, 'example-pairing', abort.signal)
    await vi.waitFor(() => expect(socket).toHaveBeenCalledOnce())
    expect(sdk.token).toHaveBeenLastCalledWith({ authorizationParams: { audience: 'https://api.example', scope: 'perch:connect' } })
    expect(network).toHaveBeenLastCalledWith(service + '/v1/tickets', expect.objectContaining({
      method: 'POST', redirect: 'error', credentials: 'omit', mode: 'same-origin',
      headers: { Authorization: 'Bearer test-access', 'Content-Type': 'application/json' },
      body: JSON.stringify({ room: keys.room, role: 'viewer' }),
    }))
    expect(socket).toHaveBeenCalledWith('wss://perch.example/v1/rooms/' + keys.room + '/viewer',
      ['perch1', 'key.' + keys.auth, 'ticket.' + ticket])
    abort.abort()
    await expect(opening).rejects.toThrow()
    expect(signOut.isConnected).toBe(true)
    network.mockResolvedValueOnce(new Response(null, { status: 401 }))
      .mockResolvedValueOnce(new Response(null, { status: 401 }))
    await act(async () => {
      await expect(viewerTicket(service, room, new AbortController().signal)).rejects.toThrow('Ticket unavailable')
    })
    expect(screen.queryByText('Add camera')).toBeNull()
    expect(screen.getByRole('button', { name: 'Sign in' })).toBeDefined()
    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }))
    expect(sdk.logout).toHaveBeenCalledWith({ logoutParams: { returnTo: service + '/' } })
  })

  it('refreshes once after a rejected login and leaves expiry to the service clock', async () => {
    vi.resetModules()
    const account = await import('../lib/account')
    await account.startAccount()
    network.mockResolvedValueOnce(new Response(null, { status: 401 }))
      .mockResolvedValueOnce(Response.json({ ticket, expiresAt: Date.now() - 30000 }, { status: 201 }))
    await expect(account.viewerTicket(service, room, new AbortController().signal)).resolves.toBe(ticket)
    expect(sdk.token).toHaveBeenLastCalledWith(expect.objectContaining({ cacheMode: 'off' }))
  })

  it('keeps a page without a way to its camera below the daily tickets', async () => {
    vi.resetModules()
    const account = await import('../lib/account')
    await account.startAccount()
    network.mockClear()
    const clock = vi.spyOn(Date, 'now')
    const start = new Date().getTime()
    const ask = (address = room) => account.viewerTicket(service, address, new AbortController().signal).then(() => true, () => false)
    try {
      let used = 0
      // The page searches about every 30 seconds, for a whole day.
      for (let at = 0; at < 86_400_000; at += 30_000) {
        clock.mockReturnValue(start + at)
        if (await ask()) used++
      }
      expect(used).toBeGreaterThan(40)
      expect(used).toBeLessThan(60)
      expect(network).toHaveBeenCalledTimes(used)
      for (let i = 0; i < 4; i++) await ask()
      expect(await ask()).toBe(false)
      account.allowAttempt()
      expect(await ask()).toBe(true)
      expect(await ask()).toBe(false)
      expect(await ask('c'.repeat(64))).toBe(true)
      account.forgetAttempts(room)
      expect(await ask()).toBe(true)
    } finally {
      clock.mockRestore()
    }
  })

  it('asks for a shared room only with a family code', async () => {
    vi.resetModules()
    const { startAccount } = await import('../lib/account')
    const { openTunnel } = await import('../lib/tunnel')
    await startAccount()
    vi.stubGlobal('WebSocket', class { close() {} })
    const code = 'g0123456789abcdef.' + 'A'.repeat(32)
    const abort = new AbortController()
    network.mockClear()
    const opening = openTunnel(service, code, abort.signal)
    await vi.waitFor(() => expect(network).toHaveBeenCalledOnce())
    expect(JSON.parse(String(network.mock.calls[0][1].body))).toEqual({ room: (await awayKeys(code)).room, role: 'viewer', shared: true })
    abort.abort()
    await expect(opening).rejects.toThrow()
  })

  it('offers the customer page only to customers, and opens only Stripe', async () => {
    vi.resetModules()
    network.mockResolvedValueOnce(Response.json({ accountId, plan: 'plus_test', checkout: false, manage: true }))
    const { App: Fresh } = await import('../App')
    render(<Fresh />)
    const manage = await screen.findByRole('button', { name: 'Manage or cancel plan' })
    expect(screen.queryByRole('button', { name: 'Try Plus in test checkout' })).toBeNull()
    network.mockResolvedValueOnce(Response.json({ url: 'https://stripe.invalid/' }, { status: 201 }))
    fireEvent.click(manage)
    expect((await screen.findByRole('alert')).textContent).toContain('plan page is unavailable')
    expect(network).toHaveBeenLastCalledWith(service + '/v1/portal', expect.objectContaining({ method: 'POST' }))
  })

  it('never opens a socket when a ticket is malformed or refused twice', async () => {
    vi.resetModules()
    const { startAccount } = await import('../lib/account')
    const { openTunnel } = await import('../lib/tunnel')
    await startAccount()
    const socket = vi.fn()
    vi.stubGlobal('WebSocket', socket)
    for (const response of [
      Response.json({ ticket, expiresAt: 0 }, { status: 201 }),
      Response.json({ ticket: 'bad', expiresAt: Date.now() + 10000 }, { status: 201 }),
      new Response(null, { status: 401 }),
    ]) {
      network.mockResolvedValueOnce(response)
      if (response.status === 401) network.mockResolvedValueOnce(new Response(null, { status: 401 }))
      await expect(openTunnel(service, 'example-pairing', new AbortController().signal)).rejects.toThrow()
    }
    expect(socket).not.toHaveBeenCalled()
  })
})

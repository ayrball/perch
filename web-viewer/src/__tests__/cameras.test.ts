import { describe, it, expect, vi } from 'vitest'
import {
  STORAGE_KEY,
  isHost,
  loadCameras,
  loadMode,
  mergeHosts,
  parsePairingCode,
  saveCameras,
  saveMode,
  withCamera
} from '../lib/cameras'
import { makeCamera, pairingCode } from '../test-utils/fixtures'

const valid = { v: 1, id: 'cam-1', name: 'Haustür 🏠', port: 8080, token: 'secret-token', hosts: ['192.168.1.5', '100.101.1.2'] }
const { v: _version, ...validCamera } = valid

describe('parsePairingCode', () => {
  it('reads a code as UTF-8, also when a chat app broke it into lines', () => {
    const code = pairingCode(valid)

    expect(parsePairingCode(code)).toEqual(validCamera)
    expect(parsePairingCode(`  ${code.replace(/(.{40})/g, '$1\n')} \n`)).toEqual(validCamera)
  })

  it('reads a code made outside this project', () => {
    // base64url of {"v":1,"id":"a","name":"Tür","port":80,"token":"12345678","hosts":["phone.local"]}
    const code =
      'perch1.eyJ2IjoxLCJpZCI6ImEiLCJuYW1lIjoiVMO8ciIsInBvcnQiOjgwLCJ0b2tlbiI6IjEyMzQ1Njc4IiwiaG9zdHMiOlsicGhvbmUubG9jYWwiXX0'
    expect(parsePairingCode(code)).toEqual({ id: 'a', name: 'Tür', port: 80, token: '12345678', hosts: ['phone.local'] })
  })

  it.each([
    ['nothing', ''],
    ['only the prefix', 'perch1.'],
    ['no base64', 'perch1.!!!'],
    ['a web address', 'https://example.com'],
    ['another version of the prefix', pairingCode(valid).replace('perch1', 'perch2')],
    ['a cut-off code', pairingCode(valid).slice(0, -9)],
    ['bytes that are not UTF-8', `perch1.${btoa('{"v":1,"name":"\xff"}').replace(/=+$/, '')}`],
    ['a list', pairingCode([valid])],
    ['another version', pairingCode({ ...valid, v: 2 })],
    ['a version as text', pairingCode({ ...valid, v: '1' })],
    ['an empty id', pairingCode({ ...valid, id: '' })],
    ['an id with a slash', pairingCode({ ...valid, id: 'a/b' })],
    ['an empty token', pairingCode({ ...valid, token: '' })],
    ['a token with a line break', pairingCode({ ...valid, token: 'bad\r\nHeader: x' })],
    ['port 0', pairingCode({ ...valid, port: 0 })],
    ['port 65536', pairingCode({ ...valid, port: 65536 })],
    ['half a port', pairingCode({ ...valid, port: 80.5 })],
    ['a port as text', pairingCode({ ...valid, port: '8080' })],
    ['no hosts', pairingCode({ ...valid, hosts: [] })],
    ['nine hosts', pairingCode({ ...valid, hosts: Array.from({ length: 9 }, (_, i) => `10.0.0.${i}`) })],
    ['one bad host among good ones', pairingCode({ ...valid, hosts: ['10.0.0.1', 'evil.com/path?'] })]
  ])('refuses %s', (_name, code) => {
    expect(parsePairingCode(code)).toBeNull()
  })

  it('uses a plain name when the code has none', () => {
    expect(parsePairingCode(pairingCode({ ...valid, name: ' \n ' }))?.name).toBe('Camera')
  })
})

describe('isHost', () => {
  it('accepts IPv4 addresses and hostnames', () => {
    for (const host of ['192.168.1.5', 'phone', 'phone.local', 'Pixel-6a.tail1234.ts.net']) expect(isHost(host)).toBe(true)
  })

  it('refuses anything that is more than a host, or that a browser reads as another address', () => {
    const bad = ['', 'a@b', 'a:80', 'a/b', 'a b', '[::1]', '::1', 'http://a', 'a..b', '-a', 'ü.de', '999.1.1.1', '192.168.1', '2130706433', '0x7f.1', '010.0.0.1', 5, null]
    for (const host of bad) expect(isHost(host), String(host)).toBe(false)
  })
})

describe('saved cameras', () => {
  it('keeps several cameras, and pairing the same id again replaces the old entry in place', () => {
    const first = makeCamera()
    const second = makeCamera({ id: 'cam-2', name: 'Garden' })
    const renewed = makeCamera({ token: 'another-token', hosts: ['10.0.0.7'] })

    const cameras = withCamera(withCamera([first], second), renewed)

    expect(cameras).toEqual([renewed, second])
    expect(saveCameras(cameras)).toBe(true)
    expect(loadCameras()).toEqual(cameras)
  })

  it('ignores damaged entries', () => {
    localStorage.setItem(STORAGE_KEY, JSON.stringify([makeCamera({ hosts: ['evil.com/x'] }), null, makeCamera({ id: 'ok' })]))
    expect(loadCameras().map(camera => camera.id)).toEqual(['ok'])
    localStorage.setItem(STORAGE_KEY, '{nonsense')
    expect(loadCameras()).toEqual([])
  })

  it('deletes the single-camera settings of earlier versions, which hold a token', () => {
    localStorage.setItem('perch.viewer.config.v1', '{"token":"old"}')
    expect(loadCameras()).toEqual([])
    expect(localStorage.getItem('perch.viewer.config.v1')).toBeNull()
  })

  it('reports when the browser refuses to save', () => {
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('full', 'QuotaExceededError')
    })
    expect(saveCameras([makeCamera()])).toBe(false)
  })

  it('remembers the view', () => {
    expect(loadMode()).toBe('wall')
    saveMode('day')
    expect(loadMode()).toBe('day')
  })
})

describe('mergeHosts', () => {
  it('takes over the list the camera reports', () => {
    expect(mergeHosts(['10.0.0.1', '10.0.0.2'], ['10.0.0.3', '10.0.0.1'], '10.0.0.1')).toEqual(['10.0.0.3', '10.0.0.1'])
  })

  it('keeps the address in use, and the old list when the new one is empty or unusable', () => {
    expect(mergeHosts(['phone.local'], ['10.0.0.3'], 'phone.local')).toEqual(['10.0.0.3', 'phone.local'])
    expect(mergeHosts(['10.0.0.1'], [], '10.0.0.1')).toEqual(['10.0.0.1'])
    expect(mergeHosts(['10.0.0.1'], ['evil.com/x'], '10.0.0.1')).toEqual(['10.0.0.1'])
  })

  it('never grows past eight addresses', () => {
    const many = Array.from({ length: 12 }, (_, i) => `10.0.0.${i + 1}`)
    const merged = mergeHosts(['phone.local'], many, 'phone.local')
    expect(merged).toHaveLength(8)
    expect(merged).toContain('phone.local')
  })
})

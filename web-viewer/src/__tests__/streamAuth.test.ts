import { describe, it, expect } from 'vitest'
import { streamAuthHeader } from '../lib/streamAuth'

describe('streamAuthHeader', () => {
  it('sends nothing for empty or blank credentials', () => {
    expect(streamAuthHeader('')).toBeNull()
    expect(streamAuthHeader('   ')).toBeNull()
  })

  it('uses Basic with base64(user:password) when a colon is present', () => {
    expect(streamAuthHeader('viewer:secret')).toBe(`Basic ${btoa('viewer:secret')}`)
  })

  it('keeps colons inside the password (split on the first colon only)', () => {
    expect(streamAuthHeader('viewer:pa:ss:word')).toBe(`Basic ${btoa('viewer:pa:ss:word')}`)
    expect(atob(streamAuthHeader('viewer:pa:ss')!.slice(6))).toBe('viewer:pa:ss')
  })

  it('encodes unicode as UTF-8 before base64', () => {
    const header = streamAuthHeader('zoë:pässwörd€')!
    const bytes = Uint8Array.from(atob(header.slice(6)), c => c.charCodeAt(0))
    expect(new TextDecoder().decode(bytes)).toBe('zoë:pässwörd€')
  })

  it('uses Bearer for a value without a colon', () => {
    expect(streamAuthHeader('abc.def-123')).toBe('Bearer abc.def-123')
    expect(streamAuthHeader('  tok  ')).toBe('Bearer tok')
  })
})

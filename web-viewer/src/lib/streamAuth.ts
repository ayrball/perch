/** UTF-8 safe base64. */
function toBase64(text: string): string {
  let binary = ''
  new TextEncoder().encode(text).forEach(byte => {
    binary += String.fromCharCode(byte)
  })
  return btoa(binary)
}

/**
 * Authorization header for MediaMTX WHEP/WHIP (the phone applies the same rule):
 * empty gives none, "user:password" gives Basic (split on the first colon, so the
 * password may contain colons), anything else is sent as a Bearer token.
 */
export function streamAuthHeader(credentials: string): string | null {
  const value = credentials.trim()
  if (!value) return null
  return value.includes(':') ? `Basic ${toBase64(value)}` : `Bearer ${value}`
}

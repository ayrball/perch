/**
 * Everything two devices need to find each other through the Perch service, made from the camera's
 * access code. The service only ever gets `auth`, from which neither the code nor the other keys
 * can be worked out, so it cannot read or change what it passes on. AwayKeys.kt in the Android app
 * does the same; both are tested with service/test-vectors.json.
 */
export interface AwayKeys {
  /** Lets a device into the room. */
  auth: string
  /** The address of the room at the service. */
  room: string
  sealOffer: (sdp: string, nonce?: Bytes) => Promise<string>
  /** Null when it was not made with this camera's code for this offer, or changed on the way. */
  openAnswer: (sealed: string, sealedOffer: string) => Promise<string | null>
  /** Shows that a device knows the access code, without sending it. */
  proof: (challenge: string) => Promise<string>
}

type Bytes = Uint8Array<ArrayBuffer>

const NONCE_BYTES = 12
const SALT = 'perch away v1'

const utf8 = (text: string): Bytes => new TextEncoder().encode(text)
const hex = (bytes: Uint8Array) => Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
const random = (length: number): Bytes => crypto.getRandomValues(new Uint8Array(length))

export const newChallenge = () => hex(random(16))

/** Browsers only have the needed cryptography on https pages and on localhost. */
export const canSeal = (): boolean => globalThis.crypto?.subtle !== undefined

function toBase64Url(bytes: Uint8Array): string {
  let binary = ''
  bytes.forEach(byte => (binary += String.fromCharCode(byte)))
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

const fromBase64Url = (text: string): Bytes =>
  Uint8Array.from(atob(text.replace(/-/g, '+').replace(/_/g, '/')), char => char.charCodeAt(0))

const sha256 = async (bytes: Bytes): Promise<Bytes> => new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))

async function hmac(key: Bytes, data: Bytes): Promise<Bytes> {
  const imported = await crypto.subtle.importKey('raw', key, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign'])
  return new Uint8Array(await crypto.subtle.sign('HMAC', imported, data))
}

export async function awayKeys(token: string): Promise<AwayKeys> {
  const root = await hmac(utf8(SALT), utf8(token))
  // HKDF-SHA256, one block
  const derive = (purpose: string) => hmac(root, new Uint8Array([...utf8(purpose), 1]))
  const aes = async (purpose: string, usage: KeyUsage) =>
    crypto.subtle.importKey('raw', await derive(purpose), 'AES-GCM', false, [usage])
  const [authKey, helloKey, offerKey, answerKey] = await Promise.all([
    derive('service'),
    derive('hello'),
    aes('offer', 'encrypt'),
    aes('answer', 'decrypt'),
  ])
  const room = hex(await sha256(authKey))

  return {
    auth: hex(authKey),
    room,
    async sealOffer(sdp, nonce = random(NONCE_BYTES)) {
      const algorithm = { name: 'AES-GCM', iv: nonce, additionalData: utf8(`offer|${room}`) }
      const sealed = await crypto.subtle.encrypt(algorithm, offerKey, utf8(sdp))
      return toBase64Url(new Uint8Array([...nonce, ...new Uint8Array(sealed)]))
    },
    async openAnswer(sealed, sealedOffer) {
      try {
        const bytes = fromBase64Url(sealed)
        const context = `answer|${room}|${hex(await sha256(utf8(sealedOffer)))}`
        const algorithm = { name: 'AES-GCM', iv: bytes.slice(0, NONCE_BYTES), additionalData: utf8(context) }
        return new TextDecoder().decode(await crypto.subtle.decrypt(algorithm, answerKey, bytes.slice(NONCE_BYTES)))
      } catch {
        return null
      }
    },
    proof: async challenge => hex(await hmac(helloKey, utf8(challenge))),
  }
}

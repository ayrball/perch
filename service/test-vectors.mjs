// Prints test-vectors.json: the reference that both the Android app and the web viewer are tested with.
import { createCipheriv, createHash, createHmac, hkdfSync } from 'node:crypto'

const token = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefgh'
const key = purpose => Buffer.from(hkdfSync('sha256', token, 'perch away v1', purpose, 32))
const sha = data => createHash('sha256').update(data).digest('hex')
function seal(secret, context, text, nonce) {
  const cipher = createCipheriv('aes-256-gcm', secret, nonce)
  cipher.setAAD(Buffer.from(context))
  return Buffer.concat([nonce, cipher.update(text, 'utf8'), cipher.final(), cipher.getAuthTag()]).toString('base64url')
}
const auth = key('service')
const room = sha(auth)
const sdp = 'v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=Haustür 🏠\r\n'
const nonce = Buffer.from('000102030405060708090a0b', 'hex')
const offer = seal(key('offer'), `offer|${room}`, sdp, nonce)
const answer = seal(key('answer'), `answer|${room}|${sha(offer)}`, sdp, nonce)
const challenge = '00112233445566778899aabbccddeeff'
const proof = createHmac('sha256', key('hello')).update(challenge).digest('hex')
console.log(JSON.stringify({ token, auth: auth.toString('hex'), room, sdp, nonce: nonce.toString('hex'), offer, answer, challenge, proof }, null, 2))

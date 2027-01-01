import { Response } from 'miniflare'
import { exportPKCS8, generateKeyPair, jwtVerify } from 'jose'
import { fixture } from './local.mjs'

const keys = await generateKeyPair('RS256', { extractable: true })
const email = 'sender@perch-test.iam.gserviceaccount.com'
const oauth = 'https://oauth2.googleapis.com/token'
const fcm = 'https://fcm.googleapis.com/v1/projects/perch-test/messages:send'

export async function pushFixture(overrides = {}, respond = () => Response.json({ name: 'mock' }), onAuth) {
  const messages = []
  const assertions = []
  const f = await fixture({
    FCM_ENABLED: 'on', FCM_PROJECT_ID: 'perch-test', FCM_CLIENT_EMAIL: email,
    FCM_PRIVATE_KEY: await exportPKCS8(keys.privateKey), ...overrides,
  }, async request => {
    if (request.method !== 'POST') return Response.error()
    if (request.url === oauth) {
      const fields = new URLSearchParams(await request.text())
      const { payload } = await jwtVerify(fields.get('assertion'), keys.publicKey, {
        audience: oauth, issuer: email, algorithms: ['RS256'],
      })
      assertions.push({ ...payload, grant: fields.get('grant_type') })
      await onAuth?.()
      return Response.json({ access_token: 'local-only', expires_in: 3600 })
    }
    if (request.url === fcm && request.headers.get('authorization') === 'Bearer local-only') {
      messages.push(await request.json())
      return respond(messages.length)
    }
    return Response.error()
  })
  return { f, assertions, messages }
}

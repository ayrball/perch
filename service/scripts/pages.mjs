// Puts the built web viewer into public/, with the headers it needs on the internet.
import { cpSync, existsSync, rmSync, writeFileSync } from 'node:fs'

const from = new URL('../../web-viewer/dist/', import.meta.url)
const to = new URL('../public/', import.meta.url)
if (!existsSync(new URL('index.html', from))) {
  console.error('Build the web viewer first: npm ci && npm run build in web-viewer/')
  process.exit(1)
}
rmSync(to, { recursive: true, force: true })
cpSync(from, to, { recursive: true })
writeFileSync(
  new URL('_headers', to),
  `/*
  Content-Security-Policy: default-src 'self'; connect-src 'self' https: wss:; img-src 'self' blob: data:; media-src 'self' blob:; style-src 'self' 'unsafe-inline'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'
  Referrer-Policy: no-referrer
  X-Content-Type-Options: nosniff
  Strict-Transport-Security: max-age=31536000
  Permissions-Policy: camera=(), geolocation=(), microphone=(self)
`,
)

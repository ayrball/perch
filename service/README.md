# Perch service

Optional. It lets viewers find a camera from any network. It introduces the two devices; after that they talk directly, or through a relay when their networks do not allow it. It also hosts the web viewer over https, so a browser can use the microphone.

It runs in **your own** Cloudflare account. Local video, alerts at home and Drive backup work without it.

## Set it up (about 15 minutes)

You need Node 22 and a free Cloudflare account.

1. Build the web viewer: `cd web-viewer`, `npm ci`, `npm run build`
2. Sign in: `cd ../service`, `npm ci`, `npx wrangler login`
3. Put it online: `npm run deploy`. It prints the address, for example `https://perch.<your name>.workers.dev`.
4. In the Cloudflare dashboard open **Realtime → TURN**, create a key, and store its two values. Each command asks for one:
   `npx wrangler secret put TURN_KEY_ID`
   `npx wrangler secret put TURN_KEY_API_TOKEN`
5. Add `perchService=https://perch.<your name>.workers.dev` to `~/.gradle/gradle.properties`, build the app, install it on every phone, and pair again. A paired viewer that is at home also learns the address by itself.

Without step 4 it works on many networks, but not on strict ones such as some mobile and company networks.

## What it can see

The two devices derive all keys from the camera's access code, which never goes to the service. See [the API document](../docs/CONTROL_API.md#from-other-networks).

- **The app:** the service sees IP addresses, when somebody connects, and sealed messages. It cannot read or change the offer and the answer, so it cannot get into the video, the sound, the clips or the controls. The relay passes on encrypted data.
- **The hosted web page:** its code comes from the service. Whoever controls your Cloudflare account could change that code and read what you type into the page. Use the app when that matters to you.

## What it costs

- Introductions use very little; Cloudflare's free plan is made for this size. A sleeping connection costs nothing.
- The relay is the part that costs money per use: at the time of writing 1,000 GB a month are free, then $0.05 for each GB. One hour of live video through it is roughly 1 GB. Check [the current price](https://developers.cloudflare.com/realtime/turn/faq/).
- `"RELAY": "off"` in `wrangler.jsonc` and `npm run deploy` stop all relay use.

**Keep private addresses private.** The default mode has no accounts. Anyone with the address can use your relay allowance.
See [Public Mode Setup](PUBLIC.md) for optional Auth0 sign-in, daily limits, Stripe test subscriptions, Android push and local load tests.

## Try it on your computer

`npm run dev` runs it on port 8787. Build the app with `-PperchService=http://10.0.2.2:8787` for an emulator. `npm test` runs the tests in Cloudflare's local runtime. `TEST_ICE_SERVERS` in `.dev.vars` replaces the relay with your own.

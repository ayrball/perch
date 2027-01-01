# Public Mode Setup

Private deployments keep the existing room protocol and relay settings.
Leave `ACCESS_MODE` unset or set it to `private` for private deployments.
Use a separate Worker for public access. Removing the mode setting restores access without sign-in.
Never retry a public connection in private mode. Unknown modes return HTTP 503.

## Local Verification

Use Node 24 in `service/`. Run `npm ci` if dependencies are missing.

1. Run `npm run typecheck`.
2. Run `npm test`.
3. Run `npm run load -- 50`.

Tests use Miniflare, a local Worker simulator, with temporary storage and generated keys.
They ignore local secrets and intercept provider requests.
The simulation accepts 1 to 50 simultaneous rooms and defaults to 24.
Each pair requests tickets, connects and exchanges an offer and answer.
Results include failures and the median and 95th percentile times in milliseconds.
The simulation does not measure video or relay bandwidth.

## Public Worker Settings

Keep all four Durable Object bindings and all three migrations from `wrangler.jsonc`.
The v2 migration adds storage for account counters, tickets and subscription state.
Use these Worker variables with your own identifiers.

```json
{
  "ACCESS_MODE": "public",
  "AUTH0_ISSUER": "https://example.us.auth0.com/",
  "AUTH0_AUDIENCE": "https://perch.example/api",
  "AUTH0_CLIENT_IDS": "nativeClientId,webClientId",
  "RELAY": "off",
  "PUBLIC_RELAY": "off"
}
```

1. Use one Auth0 tenant and one custom API with RS256 signatures.
2. Use the API identifier as the audience. Keep it distinct from both client IDs.
3. Define the API permission `perch:connect`. Allow intended users to request it.
4. Register one Native client and one Single Page Application client.
5. Register exact callback and logout URLs. Allow the viewer origin for web sign-in.
6. Include the issuer's final slash. List allowed client IDs without spaces.
7. Set the access token lifetime to 3600 seconds or less.

The Worker uses jose and the issuer's public keys to verify signatures.
It checks issuer, audience, subject, client ID (`azp`), scope, token age and expiry.
Account IDs derive from the issuer and subject. Changing issuers changes account IDs.
The Worker needs no Auth0 client secret and stores no access tokens.

## Proposed Client Contract

The owner's devices must use the same Auth0 user. Accounts have separate rooms even with identical keys.
A family member signs in with their own account. The camera opens one shared room for each family code.
Only a device with that family code can enter it. The first account that opens it as the camera owns it.
Other accounts can only watch. After the camera moves to another account, make new family codes. The camera's account pays for its relay use.
Host the viewer on the Worker origin. There is no cross-origin API support.

Use Authorization Code with PKCE. PKCE binds sign-in to the initiating client.
Request the custom API audience and `openid perch:connect`.
On Android, use the system browser and the registered app callback.
On web, use `@auth0/auth0-spa-js` with these options.

```js
const auth = await createAuth0Client({
  domain: 'example.us.auth0.com',
  clientId: 'webClientId',
  cacheLocation: 'memory',
  authorizationParams: {
    audience: 'https://perch.example/api',
    scope: 'openid perch:connect',
    redirect_uri: window.location.origin + '/',
  },
})
```

Register the exact HTTPS root URL with its final slash for this callback.
Start sign-in with `auth.loginWithRedirect()`. On return, call `auth.handleRedirectCallback()` once.
Remove callback parameters from browser history. Call `auth.getTokenSilently()` for the API access token.
Ask for sign-in again if the SDK requires it. Keep room keys out of redirects.

Send `Authorization: Bearer <access_token>` on both HTTP calls. Never send an ID token.
All response times use Unix milliseconds.

- `GET /v1/account` returns HTTP 200 with the account ID, plan and counters.
- `POST /v1/tickets` accepts `Content-Type: application/json` and up to 1024 bytes.
  Send `{"room":"<existing 64-character lowercase hex room hash>","role":"viewer"}` or use `"camera"`.
  Add `"shared":true` on both sides for the room of a family code, and only there.
  HTTP 201 returns `{"ticket":"<opaque value>","expiresAt":1798502400000}`.

Example account response

```json
{
  "accountId": "<64 lowercase hex characters>",
  "plan": "free",
  "expiresAt": null,
  "limits": { "tickets": 60, "cameraTickets": 240, "familyTickets": 240, "relayGrants": 0 },
  "usage": { "tickets": 2, "cameraTickets": 1, "familyTickets": 0, "relayGrants": 0 },
  "resetsAt": 1798502400000,
  "subscribed": false,
  "checkout": false,
  "manage": false
}
```

Keep the entire ticket, including its internal dot.

```js
new WebSocket("wss://" + location.host + "/v1/rooms/" + room + "/" + role,
  ["perch1", "key." + key, "ticket." + ticket])
```

The server selects `perch1`. It checks the room key and consumes the ticket for that room and role.
Tickets expire after 30 seconds or at the token deadline, whichever comes first.
Request a fresh ticket for each connection. Keep tokens, tickets and protocol headers out of logs.
The existing offer, answer, ready and away messages stay unchanged.

HTTP 400 means invalid input. Refresh the token once on HTTP 401.
On HTTP 429, check the account counters. Wait until reset for daily limits.
Allow 30 seconds for pending tickets and 60 seconds for IP rate limits.
Browser sockets may hide handshake errors. Use the HTTP account endpoint to check sign-in.

## Optional Stripe Test Subscriptions

The subscription webhook accepts signed test events only. Live billing remains disabled.
Leave Stripe settings absent for free accounts only.

For optional [Stripe test checkout](https://docs.stripe.com/api/checkout/sessions/create), store `STRIPE_TEST_SECRET_KEY` as a Worker secret. Use a test key only. Set `CHECKOUT_ORIGIN` to the HTTPS viewer origin with no trailing slash, path or port. The signed webhook controls subscription status. The checkout return page alone grants no access.

An account has one open checkout page at a time, for 31 minutes. It gets none while a subscription can still charge, also when a payment is late.
`POST /v1/portal` returns the Stripe customer page, where a customer can cancel. Turn on cancellation in the test customer portal settings first.
To change the price, put the earlier price IDs in `STRIPE_TEST_OLD_PRICES`, separated by commas. Otherwise current subscribers lose the plan.

1. Use a dedicated Stripe test environment. Select one recurring test price.
2. Set `STRIPE_TEST_PRICE` to its `price_...` ID.
3. Configure a test snapshot event destination at `https://<worker>/v1/stripe/webhook`.
4. Select created, updated, deleted, paused and resumed events under `customer.subscription`.
5. Use an event version with `items.data[].current_period_end` in seconds.
6. Store the endpoint signing secret as `STRIPE_TEST_WEBHOOK_SECRET` in the Worker secret store.
7. Set subscription metadata `perch_account` to the verified account ID before activation.

Only trusted server code or administrators should set that metadata. Keep it fixed.
The service tracks each Stripe subscription ID independently. Overlapping subscriptions can cover the same account.
The latest active period end determines the account expiry. Canceling one subscription preserves other active coverage.
The Worker uses Stripe's SDK to verify the raw payload and signature within 300 seconds.
It rejects live events, connected-account events and bodies over 128 KiB.
Only an active, unpaused test subscription with the configured test price grants `plus_test`.
The account response gives its period end in `expiresAt`. Scheduled cancellation retains access through the active period.
An inactive status, pause, deletion or price removal ends access on event receipt.
Older events cannot replace newer state. An `incomplete` status never replaces another one from the same second.
Otherwise revocation wins a timestamp tie. If activation ties with a refusal, send a later test update.
Subscriptions without `perch_account` belong to another product. The service answers HTTP 200 and ignores them.
There is no background reconciliation. Monitor failed deliveries and retry them.

## Usage and Relay Limits

| Plan | Viewer tickets per UTC day | Camera tickets per UTC day | Family room tickets per UTC day | Relay requests per UTC day |
| --- | ---: | ---: | ---: | ---: |
| free | 60 | 240 | 240 | 0 |
| plus_test | 600 | 960 | 960 | 48 |

Each issued ticket counts, including unused tickets. An account can hold 16 pending tickets for each role.
Viewers can never use the tickets of a camera. When a camera reconnects it uses one camera ticket, and one family room ticket for each family code.
Both clients wait longer after each ticket without a connection, up to 30 minutes. One open viewer uses fewer than 60 a day for each camera.
The IP limit is 120 requests per minute per group for connections, account calls and billing.
The existing room limits still apply. Open sockets can outlive a token or plan.
The service checks the current plan again before each public relay request.

Keep both relay switches off for a free pilot. Public relay requires `RELAY=on`, `PUBLIC_RELAY=on`,
`TURN_KEY_ID` and `TURN_KEY_API_TOKEN`. Public mode ignores `TEST_ICE_SERVERS` and private cached credentials.
TURN routes media through a relay. **Real TURN credentials can incur charges even with test subscriptions.**
Public credentials last 7 hours (25,200 seconds). Limit client reuse to 6 hours from issuance.
Private credentials retain their 12-hour lifetime. Public requests have a deployment limit of 500 per UTC day.
A reservation counts even if a later check or provider request fails.
One connection can require two requests. Limits control credential requests. They cannot cap bandwidth or total cost.
A denial returns STUN addresses for direct connections. Strict networks may then fail.
Disabling relay stops new grants. It does not recall issued credentials or end established media sessions.
When a plan ends by a Stripe event, the service revokes the credentials that it issued to that account.
If Cloudflare refuses, the webhook returns HTTP 503 and Stripe sends the event again.
Each public credential carries the account ID as `customIdentifier`, so Cloudflare's analytics show use by account.
A test subscription does not prove payment. Keep real relay disabled during testing.

## Optional Android Push

Firebase Cloud Messaging (FCM) wakes the viewer so it can fetch events with its existing authorization.
Push defaults to off. Private mode has no push routes. Account mode requires the same Auth0 user on both devices.
All clients with that user's valid `perch:connect` access token can request a wake.
The service does not assign separate camera and viewer permissions.

### Operator Setup

1. Keep `FCM_ENABLED` set to `off` for local tests.
2. Keep the `PUSH` and `PUSH_TARGETS` bindings and the v3 migration in `wrangler.jsonc`.
3. For real delivery, use the Android app's Firebase project with the FCM HTTP v1 API enabled.
4. Use a dedicated Google service account with `cloudmessaging.messages.create` permission for that project.
5. Set `FCM_PROJECT_ID` to the project ID and `FCM_CLIENT_EMAIL` to the service account email.
6. Store `FCM_PRIVATE_KEY` as a Worker secret. Use the service account's PKCS#8 PEM signing key.
7. Set `FCM_ENABLED` to `on` only when the Android client is ready.

The key can use real line breaks or escaped `\n`. Never put it in source, client code or logs.
The service signs a short-lived Google authorization request with the Firebase messaging scope.
It caches the Google access token only in memory. It does not send the Auth0 token to Firebase.
Turn off delivery with `FCM_ENABLED=off`. Account users can still unsubscribe.

### Android Contract

Send HTTPS POST requests with `Authorization: Bearer <access_token>` and `Content-Type: application/json`.
Use the same API audience and scope as tickets. Each successful request returns HTTP 200 and `{"ok":true}`.

| Endpoint | Exact JSON body | Client action |
| --- | --- | --- |
| `/v1/push/register` | `{"device":"<installation ID>","token":"<FCM registration token>"}` | Register the viewer after opt-in. |
| `/v1/push/remove` | `{"device":"<installation ID>"}` | Remove the viewer before logout, account change or opt-out. Repeated removal is safe. |
| `/v1/push/wake` | `{"eventId":"<UUID>"}` or `{}` | Request a wake after the camera saves events. |

Generate a random installation ID once. A UUID with hyphens works. Do not use personal or hardware identifiers.
Use 1 to 128 ASCII letters, digits, hyphens or underscores. Tokens allow those characters plus colons, up to 4096 characters.
The request body limit is 4608 bytes. The server rejects extra fields, including account, room and event data.
Register again when Firebase rotates the token. Renew within 30 days while the user remains subscribed.
Cancel pending registration retries when the user changes accounts. Register only for the current signed-in user.

Generate one UUID for each wake. Reuse it on all retries for that wake.
The service remembers the UUID and pending registration IDs per account for 24 hours.
Concurrent requests with the same UUID share one attempt. Retries target only failed original registrations.
A completed request returns success on replay without another send or wake quota charge.
Failed attempts and retries with pending recipients consume quota. Each legacy `{}` request starts a separate wake.
The service never sends the UUID to Firebase. Firebase can queue the Android message for up to 90 seconds.
A provider timeout after acceptance can still cause a duplicate. Do not depend on exactly one delivery.

The only message data is `{"perch":"wake"}`. There is no notification text, camera ID or event detail.
Android should check the active login and local opt-in before fetching events.
Fetch events with the current account's normal authorization. Handle duplicate and delayed wake messages.
A successful request can have no recipients. FCM acceptance does not guarantee device delivery.

### Limits and Account Changes

Both plans allow 8 active devices, 60 registration attempts and 120 wake requests per account per UTC day.
The service also permits 5 wakes per fixed minute. Each wake can reach all 8 devices.
Empty and failed wakes consume quota. Removal bypasses push quotas. The shared account IP limit still applies.

HTTP 400 indicates invalid input. HTTP 401 requires sign-in or token refresh.
HTTP 429 indicates a quota or rate limit. Avoid immediate retries.
HTTP 503 indicates disabled delivery, missing configuration or a provider failure.
A partial failure can return 503 after another device received the wake. Combine retries and use increasing delays.

Each account has its own `PushRegistry` Durable Object for quotas and installation references.
Each token has a separate `PushTarget` object addressed by a SHA-256 digest of the token.
Only the target stores the raw FCM registration token. Neither object stores room IDs or event content.
Renewing an unchanged device and token preserves its active registration ID.
Changing the device, token or account creates a new random registration ID.
The target checks that value again after Google authorization and immediately before sending.
A previous account cannot send with its old permission or remove a newer registration.
The next wake clears obsolete references. Expiry alarms remove registrations after 30 days.
FCM's `UNREGISTERED` response removes only the matching registration.

This design adds one internal call per destination and a separate authorization cache per token.
Different accounts do not share a single registry. Requests for a given token use the same target.
A request already in flight to Firebase can still arrive after logout. The service cannot recall it.

Run `npm run load:push` to simulate 40 accounts, 20 token transfers and 120 local requests.
The check requires exactly 20 simulated sends and none from old accounts or after removal.
It uses generated keys and local provider responses. It never sends real notifications.

# Optional Android Cloud Account

## Private Mode

Leave the 3 Auth0 properties unset for a private build.
Keep the existing `perchService` value for a private service.
Omit `perchService` for local use.
Private builds hide Cloud Account and disable the Auth0 redirect activity.
They use the existing `perch1, key.<room-key>` protocol without ticket requests.

## Public Mode

1. Follow [Public Mode Setup](../service/PUBLIC.md) for the separate public service.
2. Create an Auth0 Native application with token endpoint authentication set to None.
3. Enable Authorization Code and Refresh Token grants.
4. Allow offline access on the custom API.
5. Enable refresh token rotation for the Native application.
6. Allow the API permission `perch:connect`.
7. Set the access token lifetime to 3,600 seconds or less.
8. Add the Native client ID to the service's `AUTH0_CLIENT_IDS`.

Add these public values to `~/.gradle/gradle.properties`. Replace all examples.

```properties
perchService=https://perch.example
auth0Issuer=https://example.us.auth0.com/
auth0Audience=https://perch.example/api
auth0ClientId=nativeClientId
```

Use the exact service address, including any port. Do not include a path.
Match the service's issuer and audience. Keep the final slash on the issuer.
The audience identifies the API. It must differ from the client ID.
Never put a client secret, password or token in these properties.

### Android App Links

Register each installed package in Auth0 with its signing certificate SHA-256 fingerprint.
Add the matching URL to both Allowed Callback URLs and Allowed Logout URLs.

| Build | Example URL |
| --- | --- |
| Standard | `https://example.us.auth0.com/android/com.perch.cam/callback` |
| `-Psecond` | `https://example.us.auth0.com/android/com.perch.cam.second/callback` |

Use the issuer's host for both URLs.
Verify Android App Links for the signing certificate on each phone.
See the [Auth0 Android quickstart](https://auth0.com/docs/quickstart/native/android) and [Auth0.Android SDK](https://github.com/auth0/Auth0.Android).

## Connection and Sign-Out

1. Open Settings on the camera phone.
2. Select **Sign In** under **Cloud Account**.
3. Sign in with the same account on the viewer phone.
4. Pair the phones with the normal camera code.
5. Enable remote access on the camera.

The SDK opens the browser and uses Authorization Code with PKCE.
PKCE binds the authorization code to the app that started sign-in.
The app requests `openid offline_access perch:connect`.
The SDK's SecureCredentialsManager encrypts stored credentials and refreshes access tokens.
Changing the service, tenant, client ID or audience clears the previous credentials on account initialization.

Only an exact match with the configured HTTPS service uses tickets.
Each connection posts the room hash and role to `/v1/tickets`.
The request uses the access token as a Bearer credential and refuses redirects.
The WebSocket adds `ticket.<ticket>` to the existing subprotocol header.
A rejected ticket request never triggers private fallback for that service.
The service separates rooms by account, even if two accounts use the same pairing code.
A family code is different: its room is shared, so a family member can use their own account.
A different private service uses the original protocol. It receives no Auth0 credentials or tickets.

Sign Out attempts push removal, clears local credentials and starts Auth0 browser logout.
It closes account signaling sockets. It does not remove pairings or stop recording.
An existing direct video connection can continue until it disconnects.

## Verification

Run `AccountTicketsTest` and the existing away tests in the central Android test job.
The new tests use synthetic responses and intercept requests before network access.

1. Check a private build with no Auth0 properties.
2. Verify that Settings hides Cloud Account and private pairing still works.
3. Verify sign-in and sign-out callbacks on both package names in a test tenant.
4. Connect two test phones on separate networks using one test account.
5. Restart the camera app and verify automatic reconnection.
6. Check that different test accounts cannot meet with the owner's code, and can meet with a family code.
7. Sign out and verify that a new public connection requires sign-in.
8. Verify that local viewing still works without account sign-in.

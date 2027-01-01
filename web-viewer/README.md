# Perch web viewer

## Private mode

Leave VITE_PERCH_ACCESS_MODE unset for private builds.
The viewer uses the existing camera codes, browser storage and private tunnel protocol.
It does not load Auth0 or request account tickets.

Run these commands in web-viewer with PowerShell.

```powershell
npm ci
npm test
npm run build
```

## Hosted public mode

Use a separate build for the hosted viewer.
Keep the phone's embedded viewer in private mode.

1. Register a Single Page Application in Auth0.
2. Set the allowed callback and logout URLs to the exact viewer URL.
3. Set the allowed web origin to the viewer's HTTPS origin.
4. Configure the API audience to match the service's AUTH0_AUDIENCE.
5. Allow the perch:connect scope for the camera and viewer applications.
6. Include both client IDs in the service's AUTH0_CLIENT_IDS.
7. Configure the service with ACCESS_MODE=public and the matching AUTH0_ISSUER.
8. Serve the viewer and the service routes on the same HTTPS origin.

For example, use https://perch.example/viewer/ for both return URLs.
The web origin and camera service would be https://perch.example.
The service must handle /v1/account, /v1/tickets and /v1/rooms/* at the origin root.
Pass the WebSocket subprotocol header through unchanged.

Use a fresh PowerShell session for the public build.
Replace these example values with public settings.
Vite includes these settings in the browser bundle. Never put secrets in them.

```powershell
$env:VITE_PERCH_ACCESS_MODE = 'public'
$env:VITE_AUTH0_DOMAIN = 'login.example'
$env:VITE_AUTH0_CLIENT_ID = 'example-spa-client-id'
$env:VITE_AUTH0_AUDIENCE = 'https://api.example'
npm run build
```

Use the Auth0 domain without a scheme or path.
Close this PowerShell session before building the private viewer.
Public mode requires HTTPS and all three Auth0 settings.
The [official Auth0 SPA SDK](https://auth0.com/docs/libraries/auth0-single-page-app-sdk) handles redirects and keeps tokens in memory.

## Sign-in and connections

1. Sign in on the camera phone.
2. Sign in to the viewer with the same account.
3. Add a camera with a code for this service.
4. Use Settings to sign out.

The viewer checks GET /v1/account before loading cameras.
Each account has a separate list of paired cameras in this browser.
Sign-out leaves that list on the device. Remove cameras before leaving a shared browser.
An account does not change the permissions in a camera code.

For each new tunnel, the viewer requests a single-use ticket.
It sends Authorization: Bearer <access_token> to POST /v1/tickets with {"room":"<room hash>","role":"viewer"}.
Both account requests use the exact HTTPS origin and refuse redirects.
The WebSocket offers perch1, key.<room key> and ticket.<ticket> as subprotocols.
The viewer sends no account token in the socket URL or protocols.
The camera needs its own camera-role ticket for the same account and room.
The service separates rooms by account. Different accounts cannot meet in one room.

A refused session requires sign-in again. A ticket limit pauses new requests for at least one minute.
If the daily allowance runs out, retries can fail until the service resets the allowance.

## Viewer controls

- Use Wall to select Auto, Two columns or Stack. Drag a camera onto its destination.
- For touch or keyboard use, select Reorder, the camera, its destination and Done.
- Use Day to filter events. Select a thumbnail or move the slider. Open the selected event.
- Select up to three extra cameras under Compare. Only overlapping local clips appear.
- The first camera supplies sound and time. Phone clock differences affect alignment.
- Open a live view or clip for fullscreen and picture-in-picture on supported browsers.
- Use Health to check connections, recording, battery, storage and Drive status.

Live guest codes allow video only. Clips guest codes also allow events, snapshots and recordings.
Both guest types can remove the local pairing. Neither can change camera settings or start calls.

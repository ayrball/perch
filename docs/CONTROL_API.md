# 🎛️ Camera Phone API

A camera phone serves this HTTP API and the viewer web page itself, on port 8080. It is on while the phone is a camera. (After an update from a version without viewers it stays off until you tap **Add a viewer** or **Clips** once.) At home no other computer or server is needed. From other networks the same API is reached [through a tunnel](#from-other-networks).

Open `http://<phone-ip>:8080` in a browser for the web viewer, or pair the Perch app on another phone.

## Pairing code

**Add a viewer** on the camera phone shows a QR code and the same code as text:

```
perch1.<base64url of UTF-8 JSON, no padding>
{"v":1,"id":"<camera id>","name":"Front door","port":8080,"token":"<access token>","hosts":["192.168.1.50","100.101.102.103"]}
```

`hosts` lists every address the phone can be reached on (Wi-Fi, then Tailscale). A viewer tries all of them and uses the first that answers. `GET /api/status` returns the current list, so a viewer keeps up with changes. Pairing the same `id` again replaces the old entry.

`service` is present when the camera can be found from other networks: the address of its [Perch service](../service/README.md). `hosts` may be empty then.

### Security model
- Every request except CORS preflights and `/api/hello` needs `Authorization: Bearer <token>`. The token is compared in constant time.
- After 5 wrong tokens from one address in a minute that address gets `429` until the minute is up. This does not count for the phone itself (`127.0.0.1`), where every viewer from another network arrives; a token has about 185 random bits, so guessing it is hopeless anyway.
- **The pairing code contains the token. Whoever has it can watch live, play every clip and change camera settings.** Treat it like a password. *New code* on the camera phone signs every viewer out.
- It is plain HTTP on your local network, so somebody who can record that network's traffic can read the token. Live video itself is always encrypted (WebRTC). Tailscale encrypts everything.
- When the pairing has a `service`, a viewer first asks each address at home to show that it knows the token (`GET /api/hello`), and only then sends it. That stops strangers who happen to have the same address; it does not stop an attacker inside your home network, who can read plain `http` anyway. Without a `service`, and on a page that a phone serves over plain `http` (browsers do not offer the cryptography there), the token goes to every saved address. If your router gives a camera's old address to another device, that device can then receive the token; a reserved address in the router avoids this.
- The viewer page (`/`, `/assets/...`) loads without a token. It holds no data.
- Do not port-forward it to the internet. Use the Perch service or a VPN (Tailscale/WireGuard) to reach it from outside.
- The token is encrypted with a key held in the phone's Android Keystore, and app backups are disabled, so a copied settings file does not reveal it.

## Endpoints

Unless noted, bodies and responses are JSON. Every response carries `Access-Control-Allow-Origin: *` (including `401`/`4xx`), and `OPTIONS` preflights are answered without credentials.

### `GET /api/hello?challenge=<32 hex digits>`
The only request without a token. The answer `{"cameraId": "…", "proof": "<64 hex digits>"}` shows that the camera knows the access code, without telling it: HMAC-SHA256 of the challenge with the hello key [below](#keys).

### Android viewer response limits

From beta 27 each request below has a 12-second local deadline or a 25-second tunnel deadline.
The timer covers a single HTTP call, including the body. It excludes discovery and tunnel setup.
Each page has its own limit. The viewer rejects invalid UTF-8 and incomplete responses.

| GET endpoint | Maximum response size |
|---|---|
| `/api/hello` | 1,000 bytes |
| `/api/status` | 128 KiB |
| `/api/family`, `/api/settings`, `/api/messages` | 256 KiB |
| `/api/events`, `/api/recordings` | 2 MiB per page |

These deadlines do not apply to the ongoing alert stream, video, voice, photos or writes.

### `GET /api/status`
```json
{
  "deviceName": "Pixel 6a",
  "cameraId": "0b0e…",
  "cameraName": "Front door",
  "hosts": ["192.168.1.50"],
  "service": "https://perch.example.workers.dev",
  "recordMode": "MOTION",
  "savingClip": false,
  "lastClipAt": 1729999000000,
  "viewers": 1,
  "timestamp": 1730000000000,
  "recording": true,
  "cameraUnavailable": false,
  "recordingSeconds": 252,
  "segmentMinutes": 5,
  "streaming": true,
  "streamState": "LIVE",
  "motion": false,
  "people": 1,
  "objects": [{ "kind": "person", "x": 0.38, "y": 0.25, "w": 0.22, "h": 0.62 }],
  "flashlight": false,
  "camera": "back",
  "videoQuality": "1080p",
  "supportedQualities": ["720p", "1080p", "1440p", "4K"],
  "paused": false,
  "night": false,
  "zoom": 1.0,
  "exposure": 0,
  "limits": { "minZoom": 1.0, "maxZoom": 8.0, "minExposure": -12, "maxExposure": 12, "light": true },
  "canHear": true,
  "inCall": false,
  "speaking": false,
  "throttled": false,
  "sirenActive": false,
  "battery": { "percent": 92, "charging": true, "temperatureC": 33.4 },
  "storage": { "usedBytes": 123456789, "limitBytes": 8589934592, "freeBytes": 45678901234 },
  "backup": {
    "state": "connected",
    "account": "you@gmail.com",
    "autoUpload": true,
    "intervalMinutes": 15,
    "pending": 2,
    "uploaded": 40,
    "quotaUsedBytes": 4200000000,
    "quotaTotalBytes": 16106127360
  }
}
```
- `recordMode`: `MOTION` (only clips with activity are kept) or `CONTINUOUS`. In motion mode `recording` is still `true` all the time; `savingClip` says that the current file will be kept.
- `lastClipAt`: when the newest clip ended, or `null`.
- `streaming` / `streamState` only describe the optional media server, not direct viewers (`viewers`).
- `people`: how many people are in view now. `objects`: everything recognised now; `kind` is `person`, `pet` or `vehicle`, with the top-left corner and size as fractions (0–1) of the upright video frame.
- `videoQuality`: what is recorded now. It is lower than the setting when the phone cannot do that quality together with the live view, or is hot. `supportedQualities`: what the camera says it can do.
- `paused`: somebody paused recording. The live view goes on.
- `cameraUnavailable` is an optional owner-only boolean from beta59. It becomes true after 30 seconds of requested recording without a camera connection.
  A successful connection, a pause or active recording clears it. Never infer it from `recording: false`.
  Older cameras and both family access levels omit it. Treat a missing field as false. Family clients ignore it.
- From beta61, owner status includes `recordingGap: true` only after 60 seconds without recording while the camera stays fully connected and recording stays enabled.
  The camera checks the current settings and camera state again before reporting the gap.
  Recording, pausing, stopping or losing the connection clears the warning. Live video can still work during a gap.
  Older cameras and both family access levels omit the field. Treat absence as false. Ignore it for known family codes.
  Never infer a gap from `recording: false`.
- Owner status includes `autoRestarts`, the number of automatic camera restart attempts since service start.
- `lastAutoRestart` is `null`, `camera_closed`, `frames_stalled` or `recording_stalled`. Older cameras and family responses omit both fields. An attempt does not confirm recovery.
- `night`: it is dark and the camera works with its night settings.
- `limits`: the range for `zoom` and `exposure` (`POST /api/camera`), and whether this camera has a `light`. `minExposure` = `maxExposure` means exposure cannot be changed.
- `canHear`: live sound is available. `inCall`: a viewer listens or talks now. `speaking`: the phone says a message now.
- `streamState`: `IDLE`, `CONNECTING`, `LIVE` or `RECONNECTING`.
- `throttled`: the phone is hot and running at reduced quality.
- `backup.pending` counts local recordings queued for upload or uploading now.
- `backup.uploaded` counts uploaded rows with valid Drive IDs, including copies removed from the phone.
  Both counts use one database snapshot. They do not check the current contents of Google Drive.
- `backup.state`: `disconnected`, `connected` or `needs_auth` (Drive sign-in expired).
- `quotaUsedBytes` / `quotaTotalBytes` are `null` until the first successful backup check; `quotaTotalBytes` is also `null` for unlimited accounts.

### `GET /api/events?limit=50&from=<ms>&to=<ms>`
Newest first, `limit` 1–500 (default 50). `from` (inclusive) and `to` (exclusive) are optional epoch milliseconds.
```json
[{ "id": 7, "type": "PERSON", "title": "2 people", "description": "In view of the camera",
   "timestamp": 1730000000000, "people": 2, "ongoing": false, "hasSnapshot": true,
   "clipState": "ready", "clipId": 12, "clipStart": 1729999990000, "clipSeconds": 34,
   "clipBytes": 25500000, "clipBackedUp": true, "driveFileId": "1AbC…" }]
```
| `type` | Meaning |
|---|---|
| `PERSON`, `PET`, `VEHICLE` | Recognised in the picture |
| `MOTION` | Something moved, and it was none of those |
| `MESSAGE` | A visitor left a spoken message: `GET /api/events/{id}/audio` |
| `GREETING` | The phone spoke to somebody who stayed in view; `description` is what it said |
| `SYSTEM` | A problem with the camera itself, such as full storage |
| `FACE_STRANGER` | A person, saved by an older version |

`ongoing`: the same visit as an event before it, so not worth another notification. The list still has it, because it leads to another clip.

`clipState`:

| Value | Meaning |
|---|---|
| `ready` | The phone has the clip: `GET /api/clips/{clipId}/video` |
| `recording` | The clip is not finished yet. Ask again in a few seconds |
| `drive_only` | Only in Google Drive: `https://drive.google.com/file/d/{driveFileId}/view` |
| `deleted` | Removed from the phone and from Drive |
| `none` | There is no clip (for example a `SYSTEM` event) |

The camera matches an event to a file that started at or before the event.
It prefers exact coverage over the extra second allowed for rounded durations.
Within each group the latest start wins, then the highest clip ID.
If a newer file is still recording, events from its start through the camera's current time show `recording`.
Unmatched events show `recording` for up to 20 seconds while indexing finishes. Unmatched events ahead of the camera clock and system events show `none`.

The camera uses the same matching rules for owners and family viewers, including `PRIVATE_LOCAL` clips.
If a private clip wins, family viewers keep the event with `clipState: "none"` and `clipBackedUp: false`.
The camera sets `clipId`, `clipStart`, `clipSeconds`, `clipBytes` and `driveFileId` to `null`.
It never substitutes an overlapping clip, a clip within the extra second or the indexing state `recording`.

For a matched clip, the event occurs `timestamp - clipStart` ms after the clip starts.

### `GET /api/events/stream`
Stays open and sends each new event at once, as server-sent events: a line `data: <event object>` and an empty line. The clip fields are not included. A line with only `:` comes about every 50 seconds as a sign of life. A browser's `EventSource` cannot send the token, so read it with `fetch`. At most 8 are open; a new one closes the oldest.

Starting with beta 30, each stream queues at most 100 pending events.
Overflow disconnects that viewer. Reconnect and check event history before processing live events.
The server does not replay missing events on the new stream.

Android beta 28 requests uncompressed streams and rejects compressed responses.
It reads UTF-8 lines up to 65,536 bytes, excluding LF or CRLF.
Each line has a separate 120-second deadline. The viewer discards unfinished lines on disconnect.
Time spent handling an event does not count against the next line.

### `GET /api/events/{id}/audio`
What the visitor said (`audio/mp4`), for an event of type `MESSAGE`.
Clients continue to request audio by event ID. Private audio filenames stay on the camera.
Only legacy rows without a filename use the old timestamp lookup.

### `GET /api/events/{id}/snapshot`
The event's photo as `image/jpeg`, or `404`.
The Android beta 26 viewer accepts JPEG snapshots up to 2 MiB.
It rejects photos above 16 million pixels or 8192 pixels on either side.
It limits the longest decoded edge to 720 pixels in Day and 960 pixels in alerts.

### `GET /api/recordings`

The owner can list saved recordings without matching them to events. Family codes cannot list the catalog.
A family code with clips can still open every shared clip by its number, also one without an event. Private clips stay hidden.
The optional `limit` ranges from 1 to 100 and defaults to 50.
Rows use descending database ID order. A recovered clip can appear ahead of newer footage.
Pass `nextBefore` as the exclusive `before` ID for the next page. Stop when it is null.
Each item in `items` includes `clipId`, `clipStart`, `clipSeconds`, `clipBytes`, `clipState`, `clipBackedUp`, `driveFileId` and `recovered`.
Only the owner's catalog can include `privateLocal: true` for a recovered motion clip with no confirmed save decision.
These entries require `recovered: true`, `clipState: "ready"`, `clipBackedUp: false` and `driveFileId: null`.
Older cameras omit the flag. An absent flag means the viewer has no special label for this clip.
Family codes cannot list private clips, see their details in events or retrieve the files.
The catalog omits file paths and names. A local copy can expire between listing and playback.

### `GET /api/clips/{id}/video`
The clip as `video/mp4`. Supports `Range` (`206`, `416`).

### `GET /api/settings`, `POST /api/settings`
```json
{ "cameraName": "Front door", "recordMode": "MOTION", "motionDetection": true, "motionSensitivity": 0.7,
  "objectDetection": true, "videoQuality": "1080p", "nightMode": "AUTO", "nightLight": false,
  "driveKeepDays": 14, "driveMaxGb": 10, "maxStorageGb": 8,
  "alertsPeopleOnly": true, "cameraNotifications": true,
  "recordAudio": false, "viewersCanHear": true, "speakerVolume": 80,
  "greeting": false, "greetingDelaySeconds": 15, "greetingMessageId": "hello", "takeMessages": false,
  "micAllowed": true, "driveConnected": true }
```
`POST` takes any subset and returns the new settings. One invalid or unknown field refuses the whole change with `400`. `micAllowed` and `driveConnected` are read-only: the microphone permission and the Google sign-in can only be given on the camera phone.

| Field | Values |
|---|---|
| `recordMode` | `MOTION`, `CONTINUOUS` |
| `motionSensitivity` | 0–1 |
| `videoQuality` | `720p`, `1080p`, `1440p`, `4K` (about 3, 6, 11 and 20 Mbit/s) |
| `nightMode` | `AUTO`, `ON`, `OFF` |
| `nightLight` | Turn the light on when a person comes into view in the dark |
| `driveKeepDays`, `driveMaxGb` | `0` is no limit |
| `maxStorageGb` | 1–512, for clips on the phone |
| `alertsPeopleOnly`, `cameraNotifications` | Notifications on the camera phone itself |
| `recordAudio`, `viewersCanHear`, `takeMessages` | Only have an effect while `micAllowed` is true |
| `speakerVolume` | 10–100 |
| `greetingDelaySeconds` | 3–600: how long a person must stay in view |
| `greetingMessageId` | The `id` of a stored message. If that message was deleted, the first one is said |
| `takeMessages` | Only works together with `greeting`: the visitor speaks after it |

### Stored messages: `/api/messages`
The camera phone stores up to 30 messages.
A successful save or removal means the camera replaced the message list.
If the camera cannot read or replace that list, it returns HTTP 500 for a valid change.
The response omits file paths and message contents. Refresh the list before retrying after a lost connection.
If the list is unreadable, listing and playing saved messages also return HTTP 500.
Android beta 24 sends each message creation request once. Only HTTP 201 confirms creation.
A lost reply can mean the camera stored the message. Repeating a request can create a duplicate.

| Request | Body | Answer |
|---|---|---|
| `GET /api/messages` | | `[{ "id": "hello", "name": "Hello. How can I help you?", "text": "Hello. How can I help you?", "seconds": 0 }]`; `text` is `null` for a recorded voice |
| `POST /api/messages` | `{"text": "…"}` (1–300 characters) | `201` and the new message |
| `POST /api/messages` | `{"name": "…", "seconds": 4, "audio": "<Base64 of an MP4 audio file, at most 300 KB>"}` | `201` and the new message |
| `DELETE /api/messages/{id}` | | Answers `{"removed": true}` |
| `POST /api/messages/{id}/play` | | Says it through the camera phone's speaker |
| `GET /api/messages/{id}/audio` | | The recorded voice (`audio/mp4`) |
| `POST /api/say` | `{"text": "…"}` | Says it once, without storing it. Answers `{"said": "…"}` |

### Live video: `POST /api/whep`
Standard [WHEP](https://datatracker.ietf.org/doc/draft-ietf-wish-whep/), without trickle ICE. Send the complete SDP offer as `application/sdp` with a receive-only video section. The answer is `201` with the SDP and a `Location: /api/whep/{session}` header. `DELETE` that address to stop watching. A session also ends by itself about 10 seconds after the viewer is gone. `503`: 4 viewers are already watching.

### Live sound: `POST /api/whep` with an audio-only offer
Send an offer with one send-and-receive audio section and no video. It is a separate connection, so the phone's microphone is never open for somebody who only watches. The answer sends sound (`a=sendrecv` or `a=sendonly`) when `canHear` is true, and only receives (`a=recvonly`) when it is not; talking works in both cases. Attach the viewer's microphone while they talk, with `replaceTrack`. Close the connection to hang up. `503`: 2 viewers already listen or talk.

A browser only gives a page its microphone over `https` or on `localhost`. On the camera's own `http://` address a page can listen, but not talk; it can use `POST /api/say` and the stored messages.

When the viewer is on another network it adds `X-Perch-Away: 1`, and the camera then also offers the STUN and relay addresses that came with the tunnel.

### Actions
Each returns the updated status object.

| Request | Body | Notes |
|---------|------|-------|
| `POST /api/flashlight` | `{"on": true}` (omit to toggle) | `409` if the active camera has no flash (e.g. front camera) |
| `POST /api/siren` | `{"seconds": 10}` | 1–60 s, default 10. Plays the alarm sound at full alarm volume |
| `POST /api/siren/stop` | – | Also available as *Silence siren* in the phone's notification |
| `POST /api/camera/flip` | – | Takes effect at the next recording segment boundary (the current segment is saved first) |
| `POST /api/camera` | `{"zoom": 2.0, "exposure": 3, "focus": {"x": 0.5, "y": 0.4}}` | Any subset. Zoom and exposure are kept within `limits`. `focus` is a point in the picture as the viewer sees it, like the boxes in `objects`. `409` when this camera has a fixed focus, or is still starting |
| `POST /api/camera/restart` | – | Closes and opens the camera again |
| `POST /api/recording` | `{"on": false}` | Pauses or resumes recording. The live view and this API go on |

### Errors
Non-2xx responses look like `{"error": "message"}`: `400` bad input, `401` bad/missing token, `404`, `405`, `409`, `413` body over 4 KB (64 KB for a video offer, about 400 KB for a recorded message), `429` too many failed attempts, `503` busy.

## From other networks

The camera keeps one WebSocket open to its service. A viewer connects to the same *room*, and the service passes on one sealed offer and one sealed answer. With these the two devices open a WebRTC connection, directly or through a relay, and the viewer sends ordinary HTTP requests through it. They come out at `127.0.0.1:<port>` on the camera phone, so every endpoint above works the same and still needs the token. Live video and sound have WebRTC connections of their own, negotiated through the tunnel.

### Keys

All of them come from the access token `T`:

```
root      = HMAC-SHA256(key = "perch away v1", T)
key(name) = HMAC-SHA256(key = root, name || 0x01)        name: service, offer, answer, hello
auth      = hex(key(service))
room      = hex(SHA-256(key(service)))
```

`service/test-vectors.json` has an example that the Android app, the web viewer and the service are all tested with.

### Service messages

`wss://<service>/v1/rooms/<room>/camera` or `/viewer`, with `Sec-WebSocket-Protocol: perch1, key.<auth>`.

| From, to | Message |
|---|---|
| service → viewer | `{"t":"ready","ice":[…]}` the camera is there; `{"t":"away"}` it is not |
| viewer → service → camera | `{"t":"offer","data":"<sealed>"}`; the camera also gets `from` and `ice` |
| camera → service → viewer | `{"t":"answer","to":"<from>","data":"<sealed>"}` |

*Sealed* is `base64url(nonce (12 bytes) || AES-256-GCM(key, SDP))`. The additional data is `offer|<room>` for an offer and `answer|<room>|<hex(SHA-256(sealed offer))>` for an answer, so an answer only fits its own offer. A viewer that gets a second `ready` sends the same offer again. A camera works on each offer once. For 25 s a repeated one gets the same answer again, or a new one when the camera itself had to come back to the service; after that it gets nothing. A viewer that gets `away` keeps its connection open and waits for `ready`.

### In the tunnel

One data channel labelled `http` for each HTTP connection; other labels only hold the tunnel open. Binary messages (at most 16 KB) are the bytes of the connection. Text messages steer it: `a<bytes>` confirms bytes that were used, and at most 1 MB may be unconfirmed; `e` is the end of the camera's answer.

## Perch 2 family access

The camera creates up to five individual family codes. Only the owner can list and revoke them.
`GET /api/family` returns public selectors, names, clip permissions and recent access history.
`DELETE /api/family/{id}` revokes one selector. The camera closes live sessions and event streams for that family code.
Other authorized viewers and owner calls keep their sessions. Changing the owner code still closes all live sessions.
The HTTP server stops active file transfers for revoked codes. It rechecks permission before handing off a file or event stream.
Other local downloads continue. A remote tunnel may reconnect. Already delivered or buffered data remains on the viewer.
For a family proof, include the public selector as `guest` in the hello request.
Use the full family code as the bearer credential. Never put it in the URL.

A family viewer can read reduced status and open video-only live sessions.
It can close only its own live sessions. Clip access also permits event lists, streams, snapshots and recorded videos.
Videos can contain audio. Family codes do not permit controls, calls or separate voice messages.
For family codes, event rows always return `driveFileId: null` and `clipBackedUp: false`.
For private clips and clips without a local copy, the camera sends `clipState: "none"` without clip metadata.
The owner still receives the original state and backup fields.

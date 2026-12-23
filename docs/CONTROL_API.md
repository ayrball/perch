# 🎛️ Camera Phone API

A camera phone serves this HTTP API and the viewer web page itself, on port 8080. It is on while the phone is a camera. (After an update from a version without viewers it stays off until you tap **Add a viewer** or **Clips** once.) No other computer or server is needed.

Open `http://<phone-ip>:8080` in a browser for the web viewer, or pair the Perch app on another phone.

## Pairing code

**Add a viewer** on the camera phone shows a QR code and the same code as text:

```
perch1.<base64url of UTF-8 JSON, no padding>
{"v":1,"id":"<camera id>","name":"Front door","port":8080,"token":"<access token>","hosts":["192.168.1.50","100.101.102.103"]}
```

`hosts` lists every address the phone can be reached on (Wi-Fi, then Tailscale). A viewer tries all of them and uses the first that answers. `GET /api/status` returns the current list, so a viewer keeps up with changes. Pairing the same `id` again replaces the old entry.

### Security model
- Every request except CORS preflights needs `Authorization: Bearer <token>`. The token is compared in constant time.
- After 5 wrong tokens from one address in a minute that address gets `429` until the minute is up.
- **The pairing code contains the token. Whoever has it can watch live, play every clip and change camera settings.** Treat it like a password. *New code* on the camera phone signs every viewer out.
- It is plain HTTP on your local network, so somebody who can record that network's traffic can read the token. Live video itself is always encrypted (WebRTC). Tailscale encrypts everything.
- A viewer sends the token to every saved address and only then checks which camera answered. If your router gives a camera's old address to another device, that device can receive the token. A reserved address in the router avoids this.
- The viewer page (`/`, `/assets/...`) loads without a token. It holds no data.
- Do not port-forward it to the internet. Use a VPN (Tailscale/WireGuard) to reach it from outside.
- The token is encrypted with a key held in the phone's Android Keystore, and app backups are disabled, so a copied settings file does not reveal it.

## Endpoints

Unless noted, bodies and responses are JSON. Every response carries `Access-Control-Allow-Origin: *` (including `401`/`4xx`), and `OPTIONS` preflights are answered without credentials.

### `GET /api/status`
```json
{
  "deviceName": "Pixel 6a",
  "cameraId": "0b0e…",
  "cameraName": "Front door",
  "hosts": ["192.168.1.50"],
  "recordMode": "MOTION",
  "savingClip": false,
  "lastClipAt": 1729999000000,
  "viewers": 1,
  "timestamp": 1730000000000,
  "recording": true,
  "recordingSeconds": 252,
  "segmentMinutes": 5,
  "streaming": true,
  "streamState": "LIVE",
  "motion": false,
  "faceCount": 1,
  "faces": [{ "x": 0.38, "y": 0.25, "w": 0.22, "h": 0.32 }],
  "flashlight": false,
  "camera": "back",
  "videoQuality": "1080p",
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
- `faces`: top-left corner and size as fractions (0–1) of the upright video frame.
- `streamState`: `IDLE`, `CONNECTING`, `LIVE` or `RECONNECTING`.
- `throttled`: the phone is hot and running at reduced quality.
- `backup.state`: `disconnected`, `connected` or `needs_auth` (Drive sign-in expired).
- `quotaUsedBytes` / `quotaTotalBytes` are `null` until the first successful backup check; `quotaTotalBytes` is also `null` for unlimited accounts.

### `GET /api/events?limit=50&from=<ms>&to=<ms>`
Newest first, `limit` 1–500 (default 50). `from` (inclusive) and `to` (exclusive) are optional epoch milliseconds.
```json
[{ "id": 7, "type": "MOTION", "title": "Motion Detected", "description": "…",
   "timestamp": 1730000000000, "faceCount": 0, "confidence": 0.8, "hasSnapshot": true,
   "clipState": "ready", "clipId": 12, "clipStart": 1729999990000, "clipSeconds": 34,
   "clipBytes": 25500000, "clipBackedUp": true, "driveFileId": "1AbC…" }]
```
`type` is `MOTION`, `FACE_STRANGER` or `SYSTEM` (problems with the camera itself, e.g. "Storage full" or "Camera was offline for 12 min"; `confidence` is 0). `FACE_RECOGNIZED`, `TAMPER` and `PET` are reserved for future use and not produced yet.

`clipState`:

| Value | Meaning |
|---|---|
| `ready` | The phone has the clip: `GET /api/clips/{clipId}/video` |
| `recording` | The clip is not finished yet. Ask again in a few seconds |
| `drive_only` | Only in Google Drive: `https://drive.google.com/file/d/{driveFileId}/view` |
| `deleted` | Removed from the phone and from Drive |
| `none` | There is no clip (for example a `SYSTEM` event) |

The event happens `timestamp - clipStart` ms into the clip. The other clip fields are `null` when there is no clip.

### `GET /api/events/{id}/snapshot`
The event's photo as `image/jpeg`, or `404`.

### `GET /api/clips/{id}/video`
The clip as `video/mp4`. Supports `Range` (`206`, `416`).

### `GET /api/settings`, `POST /api/settings`
```json
{ "cameraName": "Front door", "recordMode": "MOTION", "motionSensitivity": 0.7, "videoQuality": "1080p",
  "driveKeepDays": 14, "driveMaxGb": 10, "alertsPeopleOnly": true, "recordAudio": false, "driveConnected": true }
```
`POST` takes any subset and returns the new settings. `driveKeepDays` and `driveMaxGb` use `0` for "no limit". `recordAudio` and `driveConnected` are read-only. One invalid or unknown field refuses the whole change with `400`.

### Live video: `POST /api/whep`
Standard [WHEP](https://datatracker.ietf.org/doc/draft-ietf-wish-whep/), without trickle ICE. Send the complete SDP offer as `application/sdp` with a receive-only video section. The answer is `201` with the SDP and a `Location: /api/whep/{session}` header. `DELETE` that address to stop watching. A session also ends by itself about 10 seconds after the viewer is gone. `503`: 4 viewers are already watching.

### Actions
Each returns the updated status object.

| Request | Body | Notes |
|---------|------|-------|
| `POST /api/flashlight` | `{"on": true}` (omit to toggle) | `409` if the active camera has no flash (e.g. front camera) |
| `POST /api/siren` | `{"seconds": 10}` | 1–60 s, default 10. Plays the alarm sound at full alarm volume |
| `POST /api/siren/stop` | – | Also available as *Silence siren* in the phone's notification |
| `POST /api/camera/flip` | – | Takes effect at the next recording segment boundary (the current segment is saved first) |
| `POST /api/quality` | `{"quality": "720p"\|"1080p"\|"4K"}` | Same: applies from the next segment |

### Errors
Non-2xx responses look like `{"error": "message"}`: `400` bad input, `401` bad/missing token, `404`, `405`, `409`, `413` body over 4 KB (64 KB for a video offer), `429` too many failed attempts, `503` busy.

# 🧪 Testing

Three layers: fast JVM unit tests, tests that run on a real phone, and a web viewer suite. Then a manual pass on hardware for the things no test can see (camera behaviour, thermals, the lock screen).

## Running everything

```bash
# Android unit tests (JVM, no device needed)
cd android && ./gradlew :app:testDebugUnitTest

# Android on-device tests (needs a connected device or emulator); keeps the app installed
cd android && ANDROID_HOME=... ./run-device-tests.sh [device-serial] [test-class]

# Web viewer
cd web-viewer && npm test && npm run build
```

Gradle needs JDK 17–21 (Kotlin 2.0 cannot parse the version string of JDK 25).
Note: Gradle's own `connectedDebugAndroidTest` **uninstalls the app from the device afterwards** (Android Gradle Plugin default), including its data.

## What each suite covers

### Android unit tests
| Area | Examples |
|---|---|
| Control API | Auth (missing / wrong / malformed token), every endpoint, input validation, clamping, error codes |
| Control server (real sockets) | CORS preflight, 401/429 lockout, oversized and chunked bodies, garbage input, slow clients cut off, concurrent clients |
| Live video, clips, settings over the API | WHEP answers and errors, byte ranges, 8 slow downloads do not block the API, events matched to the clip that shows them, no secret or file path in any answer |
| Motion clips | When a file ends, which quiet files are deleted, the quiet file before an early movement is kept |
| Drive clean-up | Age and size limits, 0 means no limit, a full Drive |
| Viewer | Pairing codes, the real client against the real server, a different camera on the same address is refused, more than one page of events, days with 23 and 25 hours |
| Retention | Which recordings are deleted, in what order, never an in-flight upload |
| Migrations | v1 → v2 SQL, never drops data, rejects downgrades |
| Streaming | WHIP client against a fake server, frame-rate limiter averages, restart backoff |
| Settings | Every settings field survives a save/load round trip (a reflection check fails if a new field is not covered), secrets never stored in plaintext, legacy plaintext tokens re-encrypted, unknown values fall back safely |
| Detection scheduling | An empty room gets ~8 motion checks/s and one face scan every 2 s; motion or a face restores full-rate face scanning for 5 s; a hot phone does less |
| Boot and downtime | Every combination of boot action, settings, camera permission and Android version; when a gap counts as downtime |
| Storage budget | The free-space margin scales with quality and segment length (a 30-minute 4K segment needs > 5 GB) |
| Misc | Thermal hysteresis, JSON reader/writer, byte formatting, token generation, motion detector (incl. buffer reuse across frames), NV21 conversion for snapshots, Basic/Bearer stream credentials |

### Android on-device tests
These need Android's real SQLite, real files and the native WebRTC libraries:
- **Migration** — the real v1 → v2 SQL on SQLite, including rollback of a failed step and "migrated schema equals fresh install".
- **Retention manager** — real files in a scratch directory: delete-after-upload only with Drive connected, oldest-first eviction, never an uploading file, stale unindexed segments recovered (not deleted) while the segment being written is left alone, no duplicate recovery, history pruning, the free-space check for the next segment.
- **Keystore secrets** — round trip on the real Android Keystore, a fresh IV per write, legacy plaintext passes through, a tampered value reads as unset instead of crashing.
- **Snapshots** — NV21 built from camera planes encodes to a JPEG of the right size and colour.
- **I420 converter** — pixel-exact checks of rotation (90/180/270), chroma planes, row padding, interleaved chroma and odd sizes on the real libyuv.
- **Direct live video** — viewers' own peer connections receive and decode frames from the camera side, two at once; a third is refused at the limit; viewers that vanish are dropped.
- **WebRTC publisher** — against a scripted WHIP server: a well-formed send-only video offer with ICE candidates and the bearer token, retry with backoff, cleanup (DELETE) of a half-open session, unreachable server, malformed URL, and 8 rapid start/stop cycles without leaking threads.

### Web viewer
Pairing codes, address search, the Wall and Day modes, clip states and playback, camera settings, and the WHEP signalling and reconnect races.

## Emulator pass of the Wall and Day version

Android 15 emulator with its simulated room camera. Two installs of the app on one device: one as the camera, one as the viewer.

| Scenario | Result |
|---|---|
| First start, permissions, camera screen | Works |
| Pair with the copied code | The camera appears in the viewer |
| Live video, Wall and Day | The moving picture arrives |
| Event list and snapshots | Works |
| Clip that is still being written | "Still recording", then it plays by itself when finished |
| Reading the camera's settings from the viewer | Works |
| Web viewer in headless Chromium, served by the camera app | Pairs with the code from the QR picture, decodes live frames, plays a clip, renames the camera |
| No motion, then motion | Quiet files are deleted, the one just before the motion is kept |
| Update from the previous version (nothing connected, no setting changed) | Stays a camera that records everything; asks to resume, because Android does not let an app start the camera after an update |
| Stop and start, dark mode, landscape | Works |

## Manual pass on real hardware (the previous version)

Device: **Google Pixel 10a, Android 16** (debug build, USB connected). Control API reached through `adb forward`; the stream pointed at a small fake WHIP server through `adb reverse`.

| Scenario | Result |
|---|---|
| Install over an existing v1 database | Migrated to v2, data kept, new column and indexes present |
| 1-minute segment rollover | Segments saved and indexed with no gaps |
| Camera flip, quality change | In-progress segment finalized cleanly, new segment on the new camera/quality |
| Flashlight via API; on the front camera | Works; front camera correctly refused (HTTP 409) |
| Fake 46 °C battery (`dumpsys battery set temp`) | Throttled and re-bound at 720p; still throttled at 43 °C; recovered below 41 °C |
| Another app (Google Camera) takes the camera for 10–35 s | Recording pauses, resumes within ~5 s of release, no unnecessary re-binds |
| Stop while the app is open | Service fully stops, API closes, wake locks released, last segment saved; dashboard offers a one-tap restart |
| Microphone permission revoked | Starts as a camera-only foreground service and records silently, no crash |
| 480 requests, 8 parallel clients + a stalled client | All answered, memory and thread count flat |
| WebRTC offer from the real service | Reached the server with the bearer token, send-only video, 6 LAN candidates; retries at 1, 2, 4, 8, 15, 15 s |
| Encoder bitrate | ~45 MB/min at 1080p (the unconfigured default was 90 MB/min) |

### Bugs this process found and fixed
Recordings at twice the needed size; a recorder that reported "recording" while receiving no video after the camera was preempted; Stop leaving a zombie service while the app was bound; a foreground-service crash on Android 14+ without the microphone; errored segments being discarded and a possible tight restart loop; uploads that cancelled and duplicated themselves; a control server that one slow client could stall; a native-memory race on shutdown; and several web-viewer issues (token sent to arbitrary `?control=` hosts, requests that could stall forever).

## Not covered yet
- The Wall and Day version on real phones, with real Wi-Fi between them, and over Tailscale.
- The web viewer in Firefox and Safari, and with several real cameras.
- Scanning the QR code with a real camera (the emulator pass pasted the code).
- Snapshot capture, storage-full pause, downtime alert and the microphone opt-in on a real phone.
- The hardened `docs/mediamtx.yml` against a real MediaMTX server.
- The Google sign-in, upload and clean-up round trip (needs a Google Cloud OAuth client and account).
- Behaviour across a real reboot, and long soak runs (hours/days).

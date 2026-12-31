# 🧪 Testing

Four layers: fast JVM unit tests, tests that run on a real phone, a web viewer suite, and tests of the service in Cloudflare's local runtime. Then a manual pass on hardware for the things no test can see (camera behaviour, thermals, the lock screen).

## Running everything

```bash
# Android unit tests (JVM, no device needed)
cd android && ./gradlew :app:testDebugUnitTest

# Android on-device tests (needs a connected device or emulator); keeps the app installed
cd android && ANDROID_HOME=... ./run-device-tests.sh [device-serial] [test-class]

# Web viewer
cd web-viewer && npm test && npm run build

# Service
cd service && npm ci && npm run typecheck && npm test
```

Gradle needs JDK 17–21 (the Kotlin compiler here does not know JDK 25).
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
| Motion | A still or grainy picture is quiet, a person walking through is not, also in the dark; lamps, clouds, one odd frame and a parked car do not count |
| People, pets, vehicles | Two looks and some movement are needed, a parked car never counts, somebody who left is forgotten, the camera looks closely at what moved |
| Night | When it counts as dark, brightening keeps the order of greys, the flashlight never turns off by itself when somebody turned it on by hand |
| Greeting and messages | One greeting per visitor, passers-by are not greeted, limits of stored messages, a damaged list |
| Viewer alerts | What each choice shows, one alert per visit, what is caught up after a pause |
| Detection scheduling | An empty room gets ~8 motion checks/s and one scan every 2 s; motion or a person restores full-rate scanning for 5 s; a hot phone does less |
| Boot and downtime | Every combination of boot action, settings, camera permission and Android version; when a gap counts as downtime |
| Storage budget | The free-space margin scales with quality and segment length (4K has a 60-second cap, while 30 minutes of 1440p needs over 3 GiB with headroom) |
| Misc | Thermal hysteresis, JSON reader/writer, byte formatting, token generation, Basic/Bearer stream credentials |

### Android on-device tests
These need Android's real SQLite, real files and the native WebRTC libraries:
- **Migration** — the real v1 → v2 SQL on SQLite, including rollback of a failed step and "migrated schema equals fresh install".
- **Retention manager** — real files in a scratch directory: delete-after-upload only with Drive connected, oldest-first eviction, never an uploading file, stale unindexed segments recovered (not deleted) while the segment being written is left alone, no duplicate recovery, history pruning, the free-space check for the next segment.
- **Keystore secrets** — round trip on the real Android Keystore, a fresh IV per write, legacy plaintext passes through, a tampered value reads as unset instead of crashing.
- **Recognition** — the real model finds a person with the camera turned 0, 90, 180 and 270 degrees, a small person, a person in the dark, and a cat as a pet; an empty wall gives nothing.
- **Snapshots** — a camera frame becomes a JPEG with the right colour and rotation.
- **Live sound** — sound arrives over a real connection, a phone without microphone permission still lets viewers talk, a third call is refused.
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

## Emulator pass of the doorbell version

Same setup, with a 140 s video as the camera: an empty street, then people walking, then the same people at 10 % brightness.

| Scenario | Result |
|---|---|
| Empty street | No alert |
| People walk in | One alert for the visit, with a picture, on the camera phone and on the viewer phone |
| Somebody stays 10 s | The greeting is spoken once; the visitor recording is dropped when nobody speaks |
| The scene goes dark | Night view turns on by itself after 4 s; the live picture shows the people clearly. Motion is found; recognising people is less certain than by day |
| Talk, Listen, Say, stored messages, brightness, night view | Work from the viewer |
| Web viewer in headless Chromium against the app | Pairs, shows events, plays a clip, reads settings and messages. The emulator's network does not carry WebRTC to the computer, so live video there was only checked against a mock |

### Watch from anywhere (Android 15 emulator, local service, local relay)

The service ran in Cloudflare's local runtime on the computer, with a small TURN server beside it. The viewers had the pairing code without any address at home.

| Scenario | Result |
|---|---|
| App, direct connection | Connected in 1.1 to 2.0 s; live picture and status |
| App, only the relay allowed on both sides | Connected in 1.6 to 2.0 s, once in 10.6 s; live picture |
| Clip through the tunnel, app side | 37 MB in 20 s, identical to the file on the phone; a part request and 30 requests, 10 at a time, all answered |
| Browser on the computer, through the relay | Live picture, listen and talk, pause and resume; a 33.5 MB clip was identical and played |
| Service stopped while somebody watches | The picture goes on; the camera returns to the service by itself |
| New code on the camera | The open tunnel closes at once and the camera moves to a new room |
| The phone goes from Wi-Fi to mobile data and back (viewer and camera on one phone, only the tunnel allowed) | The live picture came back by itself both times |
| The same offer sent 20 times | The camera works on it once and keeps running |
| Camera app stopped for 40 s and for 95 s, a phone and a browser watch, only the service path open | 1 connection to the service from each viewer in 95 s; both start to connect again within about 2 s of the camera's return and show the picture without a touch |
| Two viewers for 3 hours, the browser through the relay | The browser stopped 5 times for a few seconds, each time 9 minutes after it connected, and came back by itself. The test relay (node-turn 0.0.6) was at fault: it ends a connection when the browser renews it. Camera app, start to end: 277 to 270 open files, 93 to 96 threads, 257 to 257 MB of memory |
| The same with the relay repaired, the browser allowed to use only the relay | 25 minutes, past two renewals, without a stop. 280 MB went through the relay |

Real mobile networks, Cloudflare itself and its relay are not tried yet.

### Hands-free start (Android 15 emulator, nobody touches the phone)

Recording counts as back when the clip's length grows, not when the service is alive.

| Scenario | Result |
|---|---|
| Setup over USB with `tools/setup-camera.ps1` | Installed, permissions given, camera started, confirmed over the API |
| Restart, no screen lock | Records 32 s after Android has started |
| Restart, swipe lock | Records after 25 s; the lock screen stays in front of Perch |
| Process killed while the screen is off and locked | Records after 12 s |
| Stop pressed, then a restart | Stays off; the notification says "Perch is not recording" |
| Setup run while the phone is locked with a PIN | Stops and says to unlock the phone |

A PIN, pattern or password keeps every app's data closed until somebody enters it, so Perch waits for that; the script says so. Android 12 to 14 and Samsung's own Android are not tried yet.

Zoom, focus and the flashlight switch were tried on the emulator's front camera, which pretends to have them. The emulator records at most 720p (4K falls back to it without stopping) and ran without sound.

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
- This version on real phones, with real Wi-Fi between them, and over Tailscale.
- The Perch service on Cloudflare, its relay, and real mobile networks.
- 1440p and 4K, Low Light Boost, and a real zoom, focus and flashlight.
- How it sounds: loudness and echo while both sides talk.
- Battery use of the alerts on a viewer phone over a whole day.
- The web viewer in Firefox and Safari, and with several real cameras.
- Scanning the QR code with a real camera (the emulator pass pasted the code).
- Snapshot capture, storage-full pause, downtime alert and the microphone opt-in on a real phone.
- The hardened `docs/mediamtx.yml` against a real MediaMTX server.
- The Google sign-in, upload and clean-up round trip (needs a Google Cloud OAuth client and account).
- A reboot of a real phone, and long soak runs (hours/days).

## Perch 2.0 beta 1

Local runs cover 268 web tests and 36 service tests. The local room test completed 50 connections.
The push simulation completed 120 requests across 40 accounts with 20 device transfers and zero stale sends.
Providers were simulated. These counts do not establish real delivery rates or public capacity.
Manual emulator checks include zone settings and exiting the black camera screen with a double tap.
Check a physical phone for microphone contention, heat, lock screen, background alerts and Drive restore before release.

Android passed 264 JVM tests and 46 instrumentation tests on the Android 15 PerchTest emulator.
One cold start crashed in native sound inference with the optimized delegate active.
After disabling that delegate, five fresh app processes each loaded and ran the model eight times on silence.
The full device suite also passed. The emulator had no live microphone input.
Lint reported zero errors and 88 warnings. The phone APK passed ZIP alignment and ARM64 library segment checks for 16 KB.
The APK uses the same debug signing certificate as the local 1.3.0 installer.

## Perch 2.0 beta 2

The family tests pair Android viewer clients with a local HTTP server and a simulated camera backend.
They check owner revocation while three 16 MiB downloads run, revocation during clip lookup, and a server restart.
The removed viewer gets a partial file. The other viewer and owner receive complete files.
A separate test checks remote host lifetimes without contacting a remote provider.

The Android 15 emulator upgraded from beta 1 and passed 46 device tests.
A final change skips closed event sockets before registration. Its new regression test and the full JVM suite passed (270 tests).
Lint had zero errors and 88 warnings. The ARM APK matched the beta 1 signing certificate.
Physical phones and remote transfers over mobile data remain unverified.

## Perch 2.0 beta 3

Android passed 270 JVM tests and 59 tests on the Android 15 PerchTest emulator.
Ten recovery tests use synthetic files, real Android file descriptors and a local test provider.
They cover two-chunk round trips, cancellation, partial output, stalled reads and provider errors.
Three lifecycle tests cover waiting for resume, destruction before launch and restoring only an interruption marker.
These simulate lifecycle transitions and saved state. They do not drive the Google Drive picker.
Provider delays during open or close and a cloud provider keeping partial data remain possible.

Lint reported 0 errors and 88 warnings. The ARM APK matched the beta 2 signing certificate.
Real Drive backup and restore on a physical phone still require a separate test.

## Perch 2.0 beta 4

Android passed 278 JVM tests and 59 tests on the Android 15 PerchTest emulator.
Eight new JVM tests cover interrupted alerts, first connection retries, delayed snapshot inserts,
database resets, empty history, repeated events and clock differences.
A loopback test uses the real HTTP server and viewer client with a simulated camera clock.
It checks the first connection and a reconnect, with one status request per stream.
Lint reported 0 errors and 88 warnings. Physical notification delivery under Android battery restrictions remains unverified.

## Perch 2.0 beta 5

Android passed 281 JVM tests and 65 tests on the Android 15 PerchTest emulator.
Lint reported 0 errors and 88 warnings. The storage tests cover 96 quality and duration combinations,
10,000 indexed clips, incorrect file sizes, insufficient space and camera fallback.
The emulator used simulated free space and real files, including sparse files for size limits.
Tests check the duration limit passed to CameraX. Real 4K rollover under load remains unverified.

## Perch 2.0 beta 6

Android passed 295 JVM tests and 65 tests on the Android 15 PerchTest emulator.
Lint reported 0 errors and 88 warnings. The new JVM tests simulate clock changes,
repeated file timestamps, empty or late recording statistics, late finishes after restart
and the 10,001 millisecond gap boundary. They do not change the emulator clock.
A thrown CameraX stop during reconfiguration and physical phone recording remain unverified.

## Perch 2.0 beta 7

Android passed 306 JVM tests and 65 tests on the Android 15 PerchTest emulator.
Lint reported 0 errors and 88 warnings. New tests compare 500 events across 20,000 clips
against a reference scan. API tests simulate 20,001 clips, equal start times and overlapping files.
They verify that the same event opens the same clip on both short and long pages.
The database still limits a single timestamp to 20,000 simultaneous matches.
No real camera or large physical database was used.

## Perch 2.0 beta 8

Android passed 306 JVM tests and 78 tests on the Android 15 PerchTest emulator.
Lint reported 0 errors and 88 warnings. Thirteen new tests exercise upload cancellation,
storage pressure, receipt failures, queue retries and settings changes.
They use test files, an in-memory recording index and simulated Drive responses.
A physical device, real account changes and Google Drive transfers remain unverified.

## Perch 2.0 beta 9

Android passed 317 JVM tests and 79 tests on the Android 15 PerchTest emulator.
Lint reported 0 errors and 88 warnings. New loopback tests simulate changes to the default network.
They cover silent status, proof, history, snapshot and event requests, route reset and missed event delivery.
The Android test checks that the server observes the old event connection closing.
Physical Wi-Fi to mobile transitions, live relay traffic and Android battery restrictions need field tests.

## Perch 2.0 beta 10

Android passed 320 JVM tests and 91 tests on the Android 15 PerchTest emulator.
Lint reported 0 errors, 89 warnings and 4 hints.
Tests inspect notification content, picture suppression, cancellation targets, upgrade cleanup and tap intents.
Calendar tests cover local midnight across a daylight saving change and missing cameras.
These tests use isolated settings. They do not verify actual notification dismissal, device unlock or filter reset on a physical phone.

## Perch 2.0 beta 11

Android passed 326 JVM tests and 93 tests on the Android 15 PerchTest emulator.
Lint reported 0 errors, 89 warnings and 4 hints.
Two local video connections received frames. After revocation, only the other viewer kept its session and received new frames.
A separate owner call kept receiving audio packets when the camera removed all family permissions.
The emulator used silent audio. These tests do not measure sound quality or delivery over mobile networks.
Server tests cover revoked and retained alert streams, pending handoffs, clip permissions and shutdown.

## Perch 2.0 beta 12

Android passed 342 JVM tests and 93 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 89 warnings and 4 hints. The web viewer passed 288 tests and built successfully.
Thirteen unit tests simulate camera progress, repeated timestamps, paused recording, storage waits and retry limits.
Owner and family status tests cover restart visibility. Real camera freezes and Android retry cancellation need field tests.

## Perch 2.0 beta 13

Android passed 354 JVM tests and 94 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 89 warnings and 4 hints.
The emulator test shuts down CameraX before the camera provider callback runs.
Unit tests simulate late file completion, storage retries, pause and resume, and video delivery during shutdown.
The ARM build contains the same application bytecode as the emulator build.
A physical camera failure during shutdown and external streaming servers remain unverified.

## 2.0.0-beta14 - Android recordings library

Android passed 364 JVM tests and 95 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 89 warnings and 4 hints.
Local HTTP tests cover owner access, family refusal, page changes and exact video bytes.
An in-memory Android database checks availability filters and exclusive page boundaries.
JVM tests check pending download ownership, cancellation and unlock requirements.
The Android file picker, playback after network loss and real Drive links still need hands-on tests.
Android discards pending requests after process death. The picker can leave an empty file.

## 2.0.0-beta15 - Web recordings library

All 309 web tests and 364 Android JVM tests passed. TypeScript and the production web build passed.
The browser tests use simulated camera responses. They check owner access, family restrictions, request cancellation,
clip expiry, Drive links, navigation, settings and the 300 MiB video limit.
The test environment simulates video playback and does not implement window focus.
All six bundled viewer files match the web build byte for byte.
This change updates the bundled viewer and Android version only. No device or real browser checks ran for beta 15.

## 2.0.0-beta16 - Interrupted Drive transfers

Android passed 375 JVM tests and 96 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 89 warnings and 4 hints.
Tests use the Google upload client with an in-memory transport. They compare the actual bytes sent.
They cover changed settings, coroutine cancellation, interrupted transfers and successful responses.
The emulator test simulates enabling Only on Wi-Fi during an upload on a metered connection.
It checks the pending state, local file and a successful later retry.
Real Android network changes and transfers to a Google account still need field tests.

## 2.0.0-beta17 - Drive jobs after an outage

Android passed 380 JVM tests and 97 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 89 warnings and 4 hints.
An in-memory Android database test marks 30 clips uploaded and checks 29 later queue decisions.
It also checks that a new clip, a stuck upload and a cleanup retry still require work.
The test simulates the queue. It does not measure live Drive traffic or concurrent WorkManager jobs.

## 2.0.0-beta18 - Family clip privacy

Android passed 392 JVM tests and 97 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 89 warnings and 4 hints.
The web viewer passed 322 tests, type checks and the production build.
Local HTTP tests checked owner and family event responses, clip downloads and expired access.
Viewer tests simulated pairing again with a different code. Web tests used jsdom.
This run did not test a physical phone, a live browser or Google Drive.

## 2.0.0-beta19 - Backup recovery and diagnostic privacy

Android passed 397 JVM tests and 103 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 4 hints.
One initial home connection test started a fallback connection during a slow response.
The unchanged test passed in both later full runs with the emulator stopped.
Tests simulated Drive errors and failed writes, then checked the saved preferences on disk.
They covered recovery with no new clips and account disconnection during a write failure.
The tests did not use a live Drive account, a full physical disk or a physical phone.

## 2.0.0-beta20 - Connection diagnostics

Android passed 402 JVM tests and 104 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 4 hints.
Local servers simulated a failed control request and a publishing error followed by a retry.
The tests checked the HTTP response, publisher status and Android logs for synthetic private data.
They also checked five connection failure messages and cancellation.
This run did not use a physical phone or a remote media server.

## 2.0.0-beta21 - Camera actions, messages and alerts

Android passed 416 JVM tests and 106 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 4 hints.
Tests checked local error guidance, unread HTTP error bodies and pairing refusal handling.
Message tests simulated a full list, overlapping saves and lost replies during list refresh.
Alert tests checked cancellation, the fallback callback after a database failure and private details in logs.
These tests did not use physical phones or verify notification display on a lock screen.

## 2.0.0-beta22 - Saved message recovery

Android passed 437 JVM tests and 108 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 4 hints.
The emulator rejected hard links during development. The final build uses file moves.
Tests simulated interrupted saves, damaged lists, invalid temporary files and replacement failures.
They checked that unverified recordings remain untouched and that the API reports failed saves.
We did not test a physical power cut or a real phone.

## 2.0.0-beta23 - Saved message errors in Android settings

Android passed 443 JVM tests and 109 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
A temporary Android directory simulated first use, damage to the list and recovery after repair.
Tests checked greeting choices, cancellation and uncertain changes without repeating the write.
A manual refresh after a storage error now resumes automatic retries if the connection fails.
These checks cover screen state. They do not cover physical phones or interactive screen layout.

## 2.0.0-beta24 - Voice drafts and uncertain saves

Android passed 453 JVM tests and 110 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
A local test server dropped the reply after receiving the recording.
It then returned HTTP 503 with Retry-After 0, HTTP 200 and HTTP 201 on separate requests.
The viewer sent each creation request once. Only HTTP 201 confirmed storage.
Tests checked rejection, full lists, late callbacks, duplicate warnings and owner access changes.
These checks used synthetic audio. They did not test physical microphones or screen layout.

## 2.0.0-beta25 - Private voice playback

Android passed 463 JVM tests and 114 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
The emulator played synthetic silence from memory and recovered after an invalid recording.
A loopback server verified that Stop closed a stalled download.
Tests checked the 1 MiB limit, cancellation, draft isolation, recording and message removal.
The emulator had audio disabled. We did not verify speaker output or physical phones.

## 2.0.0-beta26 - Event photo memory and time limits

Android passed 469 JVM tests and 118 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
Tests checked 2 MiB responses, missing lengths, truncated JPEGs, tall images and landscape images.
A loopback server stalled one camera while another returned a photo.
Two clients for the stalled camera shared a slot. The queued request succeeded after the timeout.
A separate test checked that cancellation freed a global slot for a third camera.
No physical phones, screen layout tests or real network measurements were involved.

## 2.0.0-beta27 - Slow camera responses

Android passed 473 JVM tests and 120 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
JVM tests checked byte limits, unknown lengths, incomplete replies and malformed UTF-8.
An emulator server sent a status response one byte per second. The viewer timed out and recovered.
A separate alert stream still delivered an event after the status deadline.
The viewer rejected an oversized status before reading the payload.
We did not directly test the 25-second tunnel deadline, real networks or physical phones.

### Beta 28 alert stream recovery

Android passed 478 JVM tests and 122 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
Loopback tests covered partial, oversized and compressed streams, then a healthy reconnect.
A 1-second test deadline stopped trickling bytes and stayed inactive between line reads.
We did not wait for the full 120-second deadline or test physical phones.

### Beta 29 offline warning recovery

Android passed 482 JVM tests and 122 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
Local test servers checked empty connections, invalid events, repeated blank lines and healthy reconnects.
The viewer confirmed recovery only after a heartbeat or successful event handling.
Unit tests used shorter timers to check the warning delay, cancellation and disconnect.
We did not time a real notification on a physical phone.

### Beta 30 stalled alert viewers

Android passed 484 JVM tests and 123 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
Tests held a socket write and close open. The queue accepted 100 pending events.
The next event released that slot without delaying another viewer or its replacement.
A loopback test on Android filled the socket buffer and queue, then verified disconnect and reconnection.
We did not test a physical phone or a mobile network.

### Beta 31 camera alert ordering and access

Android passed 490 JVM tests and 126 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
A simulated insert failure followed by 64 saved alerts produced 64 callbacks in database ID order.
Tests also covered cancellation while waiting or inserting, callback failure and private diagnostic logs.
Loopback tests revoked access before announcement and while an alert waited for its final access check.
We did not test external push delivery or physical phones.

### Beta 32 alert snapshot storage

Android passed 497 JVM tests and 128 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
An in-memory SQLite test saved 12 concurrent alerts with matching timestamps and types.
Each row retained its own bytes. The existing picture stayed unchanged.
Tests covered directory failure, interrupted writes, cancellation, rejected inserts and uncertain database results.
We used synthetic picture bytes. We did not simulate a power cut or test a physical phone.

### Beta 33 visitor audio and voice drafts

Android passed 513 JVM tests and 132 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
Tests covered SQLite upgrades through version 5, legacy playback lookup, duplicate timestamps and replaced files.
Fake recorders checked cancellation, settings changes, draft cleanup and stopping with a stalled interface.
After the final platform check adjustment, all 8 migration and visitor file device tests passed again.
Tests used synthetic data. We did not record microphone audio or test a physical phone.

### Beta 34 recording startup recovery

Android passed 523 JVM tests and 133 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
Tests covered repeated start failures, camera rebinds, pause, stop and late completion after a failed resume.
The emulator used CameraX file options with an invalid duration and a 100 ms retry on the main thread.
The test simulated audio rejection and recording startup. It did not exercise physical camera or microphone failures.

### Beta 35 recording list recovery

Android passed 532 JVM tests and 134 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
Tests covered retry delays, cancellation, uncertain results and failed lookups.
An in-memory SQLite test ignored the first insert and simulated a lost reply after the second insert.
The camera found one row and refreshed the list. A later list error did not hide the confirmed row.
These tests did not use Google Drive or a physical phone.

### Beta 36 quiet recording privacy

Android passed 548 JVM tests and 136 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
Tests covered failed deletes, marker errors, file collisions, mode changes and owner versus family access.
The emulator used synthetic files to simulate a lost save decision and a failed deletion.
A second retention manager skipped the marked file and recovered a normal interrupted recording.
The unconfirmed motion recording stayed local. Tests did not use real footage, Google Drive or a physical phone.

### Beta 37 owner recording labels

Android passed 550 JVM tests and 137 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints. The web viewer passed 325 tests and its production build.
An Android loopback test checked a private recording followed by an older page without the flag.
SQLite tests checked that invalid private rows do not hide earlier recordings.
Tests also checked family restrictions, label selection and invalid metadata.
The APK includes both updated viewers. We did not deploy the hosted viewer or test a physical phone.

### Beta 38 backup count and recording history

Android passed 553 JVM tests and 138 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
The SQLite test used 1,003 rows. It checked older uploads, local-only clips, removed files and totals above 4 GB.
It also checked that a name change reaches the list when all summary values stay the same.
A separate desktop SQLite comparison used 100,000 synthetic rows and 10,000 local files.
Median time over five runs was 59.8 ms for the old list and size queries and 10.6 ms for the new summary.
The summary still scans all rows. The desktop comparison does not measure phone performance.
No physical phone or Google Drive account was involved.

### Beta 39 Drive retirement and local retention

Android passed 558 JVM tests and 139 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
SQLite tests checked backup counts before and after upload, Drive retirement and local removal.
Missing and malformed IDs included an embedded NUL and an ID longer than 200 characters.
A synthetic file survived delete-after-upload when its Drive ID was missing.
The tests did not use Google Drive, a physical phone or existing recordings.

### Beta 40 Drive cleanup

Android passed 564 JVM tests and 142 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
A synthetic SQLite error on the second matching row rolled back both changes.
The worker helper made zero mock deletion requests after this failure.
Tests checked repeated calls, exact IDs, cancellation and settings changes.
A desktop SQLite comparison used 20,000 synthetic uploaded rows and five runs per method.
Median time was 37.79 ms for Python row filtering and 2.31 ms for the conditional update.
This comparison excluded summary refreshes. It does not measure Android or Google Drive performance.
We used no live Drive accounts, real recordings or physical phones.

### Beta 41 backup recovery

Android passed 566 JVM tests and 152 Android 15 PerchTest emulator tests.
Lint reported 0 errors, 90 warnings and 5 hints.
Run BackupDatabaseRecoveryTest and BackupDatabaseRecoveryInstrumentedTest to repeat the failure cases.
Simulated database failures stopped the current pass. A later healthy cleanup cleared the temporary warning.
Tests covered the retry limit, partial cleanup, account changes, network loss and cancellation.
The ARM debug APK passed signature, alignment, version, asset and library checks.
We used fake Drive operations. We did not test physical phones or live accounts.
The web viewer and service did not change. We skipped their suites.

### Beta 42 Drive sign-in recovery

Run DriveCleanupTest to simulate expired access without a Google account.
Nine tests cover sign-in during listing, deletion, upload recovery and final storage checks.
They also check notification ordering, cancellation, stale settings and ordinary retry behavior.
All 575 JVM tests and 152 Android 15 PerchTest emulator tests passed.
Lint reported 0 errors, 90 warnings and 5 hints.
The ARM debug APK passed signature, alignment, version, asset and library checks.
We used simulated Drive operations. We did not use physical phones or Google accounts.
The web viewer and service did not change. We skipped their suites.

### Beta 43 viewer and backup notifications

Run NotificationIdsTest and NotificationCoexistenceInstrumentedTest with notifications enabled on PerchTest.
The emulator posted two silent test notifications using the production notification slots.
Updating or cancelling one left the other visible. The isolated rerun confirmed Android ran the test without skipping it.
All 577 JVM tests and 153 Android 15 PerchTest emulator tests passed.
Lint reported 0 errors, 90 warnings and 5 hints.
The ARM debug APK passed signature, alignment, version, asset and library checks.
We did not test real phones, Google accounts or a live role switch during backup.
The web viewer and service did not change. We skipped their suites.

### Beta 44 Drive settings in viewer mode

Run AlertNavigationTest and BackupRunPolicyTest with synthetic settings.
These check warning destinations, Back, saved requests and backup scheduling decisions.
To try it on a former camera with Drive connected, select Drive on this phone in viewer Settings.
With zero paired cameras, use the same button on the camera setup screen.
All 588 JVM tests and 153 Android 15 PerchTest emulator tests passed.
Lint reported 0 errors, 90 warnings and 5 hints.
The ARM debug APK passed signature, alignment, version, asset and library checks.
We did not test the Drive screen end to end, real sign-in, physical phones or live transfers.
The web viewer and service did not change. We skipped their suites.

### Beta 45 Drive controls on small screens

Use -PdriveUiTest with :app:assembleDebug and :app:assembleDebugAndroidTest for the isolated test.
The separate com.perch.cam.driveuitest package uses a plain Application and Compose ui-test-junit4.
Run com.perch.cam.ui.DriveActionsInstrumentedTest with com.perch.cam.ui.DriveUiTestRunner on PerchTest.
The Android 15 test checked both roles at 320 dp with 2x font scale.
It checked actual line widths, visible characters, button spacing, taps and busy states with synthetic callbacks.
The first check mistook the maximum paragraph width for the rendered line width. The corrected test passed.
The normal emulator suite first failed runningTwiceIsHarmless with 966 MiB free.
Sparse test files release fewer bytes than their reported lengths. The test now models free space after deletion.
Both original assertions remain. Two more assertions check which files remain.
All 588 JVM tests, 153 normal emulator tests and 1 isolated UI test passed.
Normal lint reported 0 errors, 90 warnings and 5 hints.
The ARM debug APK passed signature, alignment, version, asset, test exclusion and library checks.
We skipped real phones and Google accounts. The web viewer and service did not change.

### Beta 46 Drive sign-in recovery

Run DriveAttemptsTest to check disconnect, cancellation, duplicate submits and late results with synthetic callbacks.
The tests also cover picker and consent launch failures and restoration within the same app process.
After process death, the owner must start sign-in again. Perch saves no pending account name in the screen state.
The separate DriveActionsInstrumentedTest checked that both roles disable disconnect while sign-in is busy.
All 598 JVM tests, 153 normal Android 15 PerchTest tests and 1 isolated UI test passed.
Lint reported 0 errors, 90 warnings and 5 hints.
The ARM debug APK passed signature, alignment, version, asset, test exclusion and library checks.
We skipped real Google consent, real phones and live backups. The web viewer and service did not change.

### Beta 47 Drive consent limit

Run DriveAttemptsTest to simulate repeated permission requests after approval.
Both account selection and sign-in with an existing account stopped after one permission prompt.
The test checked that a new manual attempt succeeded and a late reply made no changes.
All 599 JVM tests and 153 Android 15 PerchTest emulator tests passed.
Lint reported 0 errors, 90 warnings and 5 hints. The reviewer found no issues.
The ARM debug APK passed signature, alignment, version, asset, test exclusion and library checks.
We skipped live Google sign-in and real phones. The isolated layout, web and service suites cover unchanged code.

### Beta 48 camera notification recovery

Run CameraNotificationTest to simulate notification failures after saving events.
Ten JVM tests cover failure handling, fallback, changed permissions, cancellation and later delivery.
The tests check the retry flag. They do not verify sound or vibration on a phone.
All 609 JVM tests and 153 Android 15 PerchTest emulator tests passed.
Lint reported 0 errors, 90 warnings and 5 hints. Review found no remaining issues.
The ARM debug APK passed signature, alignment, version, asset, test exclusion and library checks.
We skipped physical phones, live accounts and the unchanged Drive layout, web and service suites.

### Beta 49 viewer notifications

Run ViewerNotificationsTest and AlertDeliveryTest with fake notification callbacks.
Check that a temporary offline warning failure gets one retry after 30 seconds.
Check that recovery cancels the retry and waits for cleanup before removing the warning.
Check that a blocked foreground start stops the service even if the resume notice fails.

623 JVM tests and 153 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment and asset checks. No physical phone or live service tests ran.
This change did not affect the Drive layout, web viewer or connection service. Their separate suites did not run.

### Beta 50 camera recovery notifications

Run OptionalNotificationTest for recovery, heartbeat updates and cancellation.
Run OptionalNotificationInstrumentedTest on Android for the actual resume and status methods.
The test context refuses intent setup or notification manager access. No real notifications are needed.
A failed recording status update must allow another attempt.

626 JVM tests and 156 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment, version and asset checks.
We skipped physical phones, live accounts and the unchanged Drive layout, web and service suites.

### Beta 51 camera binding recovery

CameraLifetimeTest simulates repeated failures and verifies a single 5-second retry deadline.
It checks late callbacks, pause, release and the recording decision after a manual or automatic retry.
634 JVM tests and 156 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment, version and asset checks.
Physical camera switching and hardware failures need a phone. See PERCH_2.md for the manual checks.
We skipped the unchanged Drive layout, web and service suites.

### Beta 52 camera startup recovery

CameraLifetimeTest simulates provider failures, delayed replies, repeated callbacks, service release and both startup orders.
It checks that rapid Resume and Pause commands cannot leave recording enabled after recovery.
643 JVM tests and 156 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment, version and asset checks.
We did not simulate a real CameraX failure during full service startup or use a physical phone.
We skipped the unchanged Drive layout, web and service suites.

### Beta 53 camera shutdown and private recovery

CameraReleaseTest uses simulated recording, observer, camera and worker failures during shutdown.
It checks cleanup order, interrupted waits, repeated release and late finalization.
ClipPolicyTest checks that uncertain quiet clips stay private and skip automatic backup.
Normal motion and pre-motion clips still use the existing backup rules.
657 JVM tests and 156 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment, version and asset checks.
We skipped physical camera failures, live accounts and the unchanged Drive layout, web and service suites.

### Beta 54 service shutdown and call cleanup

RecordingShutdownTest simulates failures during service cleanup and verifies shutdown order and repeated Stop.
SpeechEngineTest checks cancellation and late speech engine initialization.
LiveSoundLoopbackTest connected a WebRTC call on PerchTest and received audio packets.
Server release removed the session and both microphone references. The incoming packet count stopped increasing.
669 JVM tests and 157 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment, version and asset checks.
The emulator ran without host audio. We skipped physical microphones, live accounts and unchanged web, service and Drive layout tests.

### Beta 55 speaker volume and call interruptions

SpeakerVolumeTest uses simulated volume controls. It checks failed reads and writes, mute, manual changes and overlapping users.
PlaybackTest checks interrupted preparation, rapid call replacement and delayed speech callbacks.
690 JVM tests and 157 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment, version and asset checks.
The emulator ran without host audio. Actual loudness and Android audio routing still need a phone.
We skipped live accounts and the unchanged web, service and Drive layout suites.

### Beta 56 siren cleanup

SirenPlayerTest uses simulated audio and timers. Its 14 tests cover startup errors, stop, replacement and shutdown.
The tests also check alarm volume restoration, manual changes, read failures and rejected commands.
704 JVM tests and 157 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment, version and asset checks.
We did not sound a real alarm or change device volume. Real Android alarm routing remains unverified.
We skipped live accounts and the unchanged web, service and Drive layout suites.

### Beta 57 camera startup timeout

CameraProviderFutureTest uses virtual time to simulate a camera provider that never responds.
It checks the two replacement limit, late replies, normal failure retries, Pause and Stop.
709 JVM tests and 157 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment, version and asset checks.
We did not reproduce a hardware startup hang. CameraX may return the same pending request.
We skipped live accounts and the unchanged web, service and Drive layout suites.

### Beta 58 camera startup warning

CameraStartupTest checks the 30-second warning with virtual time, including failed reconnection during pause.
It checks resume, successful recovery, cancellation and extra updates at recording segment boundaries.
OptionalNotificationInstrumentedTest verified both notification manager attempts with the foreground guard active.
715 JVM tests and 157 Android 15 PerchTest tests passed. Lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment, version and asset checks.
We did not cause a physical camera failure or check the warning layout on Samsung.
We skipped live accounts and the unchanged web, service and Drive layout suites.

### Beta 59 owner viewer warnings

Android and web owners see the 30-second camera startup warning. Tests check family privacy,
legacy status, recovery, stale person indicators and pause or resume requests.
719 JVM tests, 337 web tests and 157 Android 15 PerchTest tests passed.
The web build passed. Android lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment and bundled asset checks. The emulator ran the debug build.
No physical phone, real browser or deployment checks. The service and Drive layout did not change.

### Beta 60 camera recording gaps

Six new virtual-time tests cover the 60-second recording warning and notification refresh.
They check startup, gaps after success, normal file changes, pause, recovery, camera reconnection and shutdown.
725 JVM tests and 157 Android 15 PerchTest tests passed. Android lint reported 0 errors, 90 warnings and 5 hints.
The ARM APK passed signature, alignment and bundled asset checks. The emulator ran the debug build.
No physical phone test. The web viewer and service did not change, so their tests did not run again.

### Beta 61 owner recording warnings

Tests check the 60-second recording gap flag, owner labels, family privacy, legacy status and recovery.
725 JVM tests, 349 web tests and 157 Android 15 PerchTest tests passed. The web build passed.
Android lint reported 0 errors, 90 warnings and 5 hints. The emulator ran the debug build.
The ARM APK passed signature, alignment and asset checks. Both bundled viewers include the new status field.
No physical phone or real browser checks. The connection service did not change. No deployment.

### Beta 62 backup recovery on network changes

Six new JVM tests cover missing network information, a network change during the check,
the retry limit, cancellation, pending sign-in warnings, and changes to backup settings.
731 JVM tests and 157 Android 15 PerchTest tests passed. Android lint reported 0 errors, 90 warnings and 5 hints.
The emulator ran the debug build. The ARM APK passed signature, alignment and asset checks.
Tests simulated network changes. No real phone or Google Drive account was used.
The web viewer and connection service did not change. Their tests did not run again.

### Beta 63 Drive status after reconnection

Twelve new JVM tests cover account changes, warning updates, interrupted uploads and network checks.
743 JVM tests passed. Android lint reported 0 errors, 90 warnings and 5 hints on the final source.
The first Android 15 emulator run timed out during process startup before any tests ran.
The main thread was runnable in Android framework code. The cause remains unconfirmed.
All 157 PerchTest tests passed on the same installation after startup.
The ARM APK passed signature, alignment and asset checks. The emulator ran the debug build.
No physical phone or Google account checks. The web viewer and connection service did not change.

### Beta 64 viewer alert cleanup

Tests cover failed alert cancellation, interrupted camera removal, incomplete camera lists,
encrypted retries and manual confirmation after a lost retry tag.
The final build passed 751 JVM tests and 168 Android 15 PerchTest tests.
An earlier run hit a connection reset in rejectsOversizedBodiesAndChunkedUploads.
The unchanged test passed in the complete rerun. Final lint reported 0 errors, 79 warnings and 5 hints.
The ARM APK passed signature, alignment and asset checks. The emulator ran the debug build.
The tests simulate Android notification failures. No physical phone or live accounts were used.
The web viewer and connection service did not change.

### Beta 65 viewer camera list recovery

Seven new JVM tests check recovery after a temporary read failure, partial results,
overlapping reads, camera removal, cancellation and healthy lists.
758 JVM tests and 168 Android 15 PerchTest tests passed. Android lint reported 0 errors, 79 warnings and 5 hints.
The ARM APK passed signature, alignment and asset checks. The emulator ran the debug build.
Unit tests simulated failed reads. No physical phone or real keystore outage was tested.
The web viewer and connection service did not change.

### Beta 66 viewer alert recovery

764 JVM tests, 168 Android 15 PerchTest tests and 3 isolated UI tests passed.
The isolated -PdriveUiTest build runs DriveActionsInstrumentedTest and AlertRecoveryInstrumentedTest.
The latter captures the notification intent and simulates delivery, service refusal and the viewer unlock gate.
It checks pending camera and settings requests, repeated taps and recreation without sending a system notification.
Android lint reported 0 errors, 79 warnings and 6 hints. The emulator ran debug builds.
The ARM APK passed signature, alignment, test exclusion and asset checks.
No real phone, live account or actual boot refusal checks. Web and connection service code did not change.

### Beta 67 viewer alerts after a pairing change

777 JVM tests, 168 Android 15 PerchTest tests and 3 isolated UI tests passed.
The new JVM tests cover changed access, rapid reversals, stale alert delivery, repeated starts and late shutdown.
Android lint reported 0 errors, 79 warnings and 6 hints.
The emulator ran debug builds. The ARM APK passed signature, alignment, test exclusion and asset checks.
No physical phone or live account tests. Web and connection service code did not change.

### Beta 68 viewer access and clip recovery

794 JVM tests, 168 Android 15 PerchTest tests and 3 isolated UI tests passed.
New tests cover pairing replacement, saved address checks, live session cleanup and interrupted downloads.
Playback tests include an address that returns while camera status stays unchanged.
Lint reported 0 errors, 79 warnings and 6 hints. PerchTest ran debug builds.
The ARM APK passed signature, alignment, test exclusion and asset checks.
No physical network switch, real camera or live service tests. Web and service code did not change.

### Beta 69 Android viewer network recovery

808 JVM tests, 171 Android 15 PerchTest tests and 3 isolated UI tests passed.
Simulated switches include two networks with identical addresses and changes during discovery and live offer preparation.
The local clip relay tests cover range requests, isolation of credentials, cancellation and shutdown.
Android MediaPlayer prepared generated silence without starting audio playback.
A cancelled socket can return EOF or a connection reset. The test accepts both and still fails on timeout.
Lint reported 0 errors, 79 warnings and 6 hints. PerchTest ran debug builds.
The ARM APK passed signature, alignment, test exclusion and asset checks.
No physical network switch, hardware playback or live service tests. Web and service code did not change.

### Beta 70 web viewer network recovery

362 web tests, 808 JVM tests and 171 Android 15 PerchTest tests passed.
Web tests simulate network events in jsdom. They check hidden tabs, revalidation, cancellation and same-address reconnects.
The tests cover pending tunnel status, delayed volume edits, clip cancellation and video and talk cleanup.
TypeScript and the production web build passed. Android lint reported 0 errors, 79 warnings and 6 hints.
The ARM APK passed signature, alignment, test exclusion and exact web asset checks.
No physical network switch, manual browser or hosted service tests. The isolated Android UI suite did not change.

### Beta 71 web viewer pairing changes

388 web tests, 808 JVM tests and 171 Android 15 PerchTest tests passed.
Simulated browser tests cover delayed storage events, replacement codes, account changes and stale commands.
They check video and sound cleanup, clip selection, message drafts and alert clicks across reconnects.
TypeScript and the production web build passed. Android lint reported 0 errors, 79 warnings and 6 hints.
The ARM APK passed signature, alignment, test exclusion and exact web asset checks.
No live account, physical phone or manual browser tests. The separate Android UI suite did not change.

### Beta 72 web notification privacy

420 web tests, 808 JVM tests and 171 Android 15 PerchTest tests passed.
Mock browser tests cover pairing removal, late clicks, permission failures, storage errors and delayed settings changes.
TypeScript and the production web build passed. Android lint reported 0 errors, 79 warnings and 6 hints.
The ARM APK passed signature, alignment, test exclusion and exact web asset checks.
Reload older viewer tabs before testing. Beta 71 tabs save settings without revisions.
No real notifications, manual browser, hardware or live account tests. The isolated Android UI suite did not change.

### Beta 73 recording rollover recovery

825 JVM tests and 171 Android 15 PerchTest tests passed.
17 new tests simulate stop exceptions, advancing recordings, activity between checks and late callbacks.
They also cover retry limits, repair delays, pause and mode changes.
Lint reported 0 errors, 79 warnings and 6 hints. PerchTest ran debug builds.
The ARM APK passed signature, alignment, test exclusion and exact web asset checks.
The tests simulate CameraX stop failures. No physical camera or forced hardware faults.
Web, service and isolated viewer UI tests did not run. Their code did not change.

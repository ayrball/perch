<div align="center">

# 🦉 Perch

[Perch 2.0 beta guide](docs/PERCH_2.md) · [Backup protection](docs/BACKUP_PROTECTION.md) · [Private and public builds](service/PUBLIC.md)

**Turn an old Android phone into an always-on security camera.**
Watch, listen and talk from your other phone or a browser, get an alert when somebody is there, and back up clips to Google Drive — no subscription, and nobody else holds your video.

[![CI](https://github.com/ayrball/perch/actions/workflows/ci.yml/badge.svg)](https://github.com/ayrball/perch/actions/workflows/ci.yml)
![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-2.2-7F52FF?logo=kotlin&logoColor=white)
![React](https://img.shields.io/badge/Web%20viewer-React%2019-61DAFB?logo=react&logoColor=black)
![License](https://img.shields.io/badge/license-PolyForm%20Noncommercial-blue)

</div>

---

## Why Perch

Most "turn your old phone into a camera" apps either stream through someone's cloud or stop working the moment the screen turns off. Perch is built for the phone that sits on a shelf for months:

- **It keeps recording with the screen off.** A foreground service holds the camera, a CPU wake lock and a high-performance Wi-Fi lock. Only clips with motion or people are kept (or everything, if you prefer), and a file cut off by a crash is recovered and kept, not deleted.
- **It never fills the phone.** Local recordings are capped (default 8 GB). If the cap is hit, already-backed-up footage goes first, then the oldest un-backed-up footage. In Drive, clips are deleted after 14 days or above 10 GB; you choose both limits. A new segment only starts when there is room for all of it (the margin scales with quality and length), and if the phone is truly full you get a "Storage full" alert instead of silence.
- **It stays cool.** Motion is checked about 8 times a second instead of on every frame, and recognition only runs at full rate right after movement, so an empty room costs very little. Above 45 °C it also drops to 720p and slows the stream, then returns to normal below 41 °C.
- **It recovers, and tells you when it couldn't.** If another app grabs the camera, or the camera stays open but stops delivering frames, Perch re-binds instead of silently recording nothing. After a reboot or a crash it resumes where Android allows it, asks for one tap where it doesn't, and records a "Camera was offline for N min" alert so gaps are never invisible.
- **Your footage stays yours.** Detection runs on the phone, and the usage reports of the detection library are switched off. Live video is encrypted between the camera phone and the viewer, also when a relay has to pass it on. Backup goes to *your* Google Drive and Perch can only see the files it created.

## Features

| | |
|---|---|
| 🎥 **Motion clips or 24/7 recording** | mp4, 720p, 1080p (≈45 MB/min), 1440p or 4K. Perch uses the best quality the phone can record together with live view |
| 🌐 **Live view** | WebRTC straight from the camera phone to up to 4 viewers: the Perch app on another phone, or any browser. No media server. (Publishing to [MediaMTX](docs/STREAMING_SETUP.md) is still possible under Advanced settings.) |
| 🧱 **Wall and Day** | Wall shows every camera at once and marks the one that sees a person. Day shows one camera, a bar for every hour, and the day's clips |
| 🧠 **People, pets and vehicles** | A learned background finds movement, then EfficientDet-Lite0 looks closely at it, all on the phone. Lamps, clouds and parked cars are ignored |
| 🔔 **Alerts on your phone** | A notification with a picture on every viewer phone, one per visit. Choose everything, people only, or off |
| 🗣️ **Listen and talk** | Both ways, like a video doorbell. The microphone is only open while somebody listens or talks |
| 👋 **Greeting and messages** | Perch can speak to a person who stays longer than you choose, and record what they answer. Store texts or your own voice and play them with one tap |
| 🌙 **Night view** | Longer exposure, Low Light Boost on Android 15 phones that have it, and a brighter live picture. Not infrared: it needs a little light. The flashlight can turn on for people |
| ☁️ **Google Drive backup** | WorkManager uploads, Wi-Fi-only by default, real sign-in verification, a notification if access is revoked or Drive is full |
| 🌍 **Watch from anywhere** | Optional: with [your own free-to-start Perch service](service/README.md), live view, calls, clips and controls work from any network, in the app and in a browser. Without it, Perch works at home or over Tailscale |
| 🎛️ **Remote controls** | Zoom, focus, brightness, night view, flashlight, siren, front or back camera, pause, restart and every setting, from any paired viewer |
| 🔗 **Pairing** | Scan the QR code on the camera phone, or paste it as text. *Make a new code* signs every viewer out |
| 🔁 **Boot / restart handling** | Auto-resume where Android allows it, a "tap to resume" notification where it doesn't, and an alert saying how long the camera was offline |
| 🔐 **Secrets** | Access tokens encrypted with an Android Keystore key; app backups disabled |

## How it fits together

```mermaid
flowchart LR
    subgraph Phone["📱 Camera phone"]
        CAM[CameraX] --> REC["Recorder<br/>motion clips"]
        CAM --> AN["Analysis stream<br/>720p"]
        AN --> DET["Motion, then people,<br/>pets and vehicles"]
        AN --> WHEP["WebRTC, one connection<br/>per viewer"]
        REC --> DB[("SQLite index")]
        DB --> UP["Drive uploader<br/>+ clean-up"]
        API["HTTP API + web page<br/>:8080 + pairing code"]
    end
    WHEP -- "live video, sound both ways" --> VIEW["📱 Viewer phone<br/>or 🖥️ browser"]
    VIEW -- "clips, events, settings" --> API
    UP --> GD[("Google Drive")]
```

## Quick start

**1. Build and install** (JDK 17–21, Node 22)

```bash
cd web-viewer && npm ci && npm run build   # the camera phone serves this page
cd ../android && ./gradlew :app:assembleDebug
```

Install `android/app/build/outputs/apk/debug/app-debug.apk` on every phone.

**2. The camera phone** — open Perch, tap **Be a camera**, allow the camera. To back up to Drive, open Settings → *Connect Google Drive* (one-time Google Cloud setup: [docs/GOOGLE_DRIVE_SETUP.md](docs/GOOGLE_DRIVE_SETUP.md)).

*Broken screen, or no wish to touch it?* Turn on USB debugging on the phone with a USB mouse. Then unplug the mouse, connect the phone to a Windows computer, and accept *Allow USB debugging* on the phone. That is one touch, or a click with a Bluetooth mouse you paired before. Then run this. It installs Perch, starts the camera and shows the pairing code on the computer. Run it again to update.

```powershell
powershell -ExecutionPolicy Bypass -File tools\setup-camera.ps1 -Name "Front door"
```

**3. Your own phone** — open Perch, tap **Watch my cameras**, and scan the code shown under **Add a viewer** on the camera phone. On a computer, open the address shown there and paste the code.

**Away from home**, choose one:

- **The Perch service.** Put [the small service](service/README.md) in your own Cloudflare account and build the app with its address (`perchService=https://…` in `~/.gradle/gradle.properties`). Viewers then find the camera from any network, and the service's own page works in any browser, with the microphone. It introduces the two devices to each other and does not get the access code. Turn it off per camera with *Watch from anywhere*.
- **Tailscale.** Install [Tailscale](https://tailscale.com) on the phones *before* you pair. The code then also contains the Tailscale address.

## Documentation

| | |
|---|---|
| [Media server](docs/STREAMING_SETUP.md) | Optional: also publish the live video to MediaMTX |
| [Camera phone API](docs/CONTROL_API.md) | Every endpoint, the status JSON, the security model |
| [Perch service](service/README.md) | Optional: watch from any network. Setup, costs, what the service can see |
| [Google Drive setup](docs/GOOGLE_DRIVE_SETUP.md) | Google Cloud project, OAuth client, how backup behaves |
| [Testing](docs/TESTING.md) | What is covered, what was checked on a real phone, how to run it all |

## Tested, honestly

Tested on an Android 15 emulator with its simulated camera: pairing two installs of the app, live video from one to the other, the Wall and Day screens, playing a finished clip, and reading a camera's settings from the viewer. An on-device test also checks that a viewer's own peer connection decodes frames. Details are in [docs/TESTING.md](docs/TESTING.md).

The web viewer was tried in Chromium against the app on that emulator.

**Not yet verified:** this version on real phones, the web viewer in Firefox and Safari, the Google sign-in and Drive clean-up against a real account, and live video over Tailscale.

## Known limits

- Talking from a browser needs `https` or `localhost`; browsers do not give their microphone to a plain `http://` page. There you can listen, type something for the phone to say, or play a stored message. The phone app can always talk.
- Up to 2 people can listen or talk at once, and 4 can watch.
- The web viewer plays clips up to 300 MB. The phone app plays longer ones.
- Perch finds people, it does not identify them. Somebody small, far away or mostly hidden can count as motion only.
- Alerts use a direct connection by default. The beta adds optional remote monitoring and [push for configured accounts](docs/PUSH.md). Android battery saving can delay notifications.
- If your router gives the camera phone a new address while no viewer is connected, scan the code again. A reserved address in the router avoids this.
- The API is plain HTTP, protected by the token. Use it at home, through the Perch service (which wraps it in an encrypted connection) or through a VPN such as Tailscale. Never open its port to the internet.
- A killed process leaves the segment being written cut off. Perch indexes it as *Recovered* rather than deleting it, but a cut-off mp4 may not play in every player.

## Repository layout

```
perch/
├── android/            Kotlin + Jetpack Compose app (package com.perch.cam)
│   └── app/src/main/java/com/perch/cam/
│       ├── camera/     CameraEngine (preview, recording, analysis, watchdog), ClipPolicy, SegmentedRecorder
│       ├── detection/  MotionDetector, ObjectDetector, ObjectTracker, AlertManager
│       ├── service/    RecordingService — the 24/7 foreground service
│       ├── streaming/  WhepServer (direct viewers), WebRTCPublisher (optional media server)
│       ├── control/    ControlApi, ControlServer, clip and page serving, SirenPlayer
│       ├── voice/      Stored messages, speaking, the greeting, visitor messages
│       ├── away/       Watching from other networks: keys, service connection, tunnel
│       ├── viewer/     Pairing, alerts, paired cameras, live connection, the day's events
│       ├── backup/     Drive helper, connector, upload worker, DriveJanitor
│       ├── storage/    RetentionPlanner / RetentionManager
│       ├── data/       SQLite database + migrations, preferences
│       └── ui/         Compose screens
├── web-viewer/         React 19 + TypeScript + Vite, served by the camera phone
├── service/            Optional Cloudflare service that introduces viewer and camera
└── docs/               Setup guides, API reference, testing notes
```

## Recording sound and the law

Sound recording is **off by default**, and turning it on asks for the microphone. In many countries and US states, recording a conversation without the consent of the people in it is illegal, even inside your own home, and video-only recording of shared or public spaces can have its own rules. You are responsible for how you use Perch: check local law, tell people the camera is there, and keep sound off where you are unsure. While sound is being recorded, the camera phone shows "With sound" and the status notification says "with sound".

Listening live opens the camera phone's microphone, and visitor messages record it. Both count as sound under these laws. "Viewers can listen" and "Visitors can leave a message" are separate switches in the camera's settings.

## Hardware tips for a phone that never sleeps

1. **Smart plug** — cycle power between roughly 20 % and 80 % battery so a permanently charging cell doesn't swell.
2. **Airflow** — heat is the main enemy; mount it where air can move.
3. **Screen** — turn brightness to minimum or let it sleep; recording continues either way.

## Third-party parts

- [EfficientDet-Lite0](https://ai.google.dev/edge/mediapipe/solutions/vision/object_detector) (int8, trained on COCO) and MediaPipe Tasks by Google, Apache License 2.0.
- The [Figtree](https://github.com/erikdkennedy/figtree) font, SIL Open Font License 1.1.

## License

Licensed under the [PolyForm Noncommercial License 1.0.0](LICENSE). You are free to use, modify and share this for personal, hobby, educational, research and other noncommercial purposes.

**Commercial use** (selling it, building a paid product or service on it, or using it in a business) needs a separate license from the author. Commercial licenses are available: get in touch via [github.com/ayrball](https://github.com/ayrball) to discuss terms.

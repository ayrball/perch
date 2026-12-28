# Optional Push Alerts

Both phones start with push off. Sign in with the same Auth0 account on both phones.
Enable away access on the camera. Select **People and motion** on the viewer.
Allow Android notifications. Select **Turn On Push Alerts** on each phone.

## Integration

- Supply public Android Firebase values in BuildConfig.FCM_APP_ID, FCM_PROJECT_ID, FCM_SENDER_ID and FCM_API_KEY.
  Use the Android application ID from Firebase for FCM_APP_ID and the numeric project number for FCM_SENDER_ID.
  Keep service credentials on the server.
- Include firebase-messaging. Register the non-exported .push.PushService for com.google.firebase.MESSAGING_EVENT.
  Keep firebase_messaging_auto_init_enabled and firebase_analytics_collection_enabled false.
  The viewer initializes the default FirebaseApp with FirebaseOptions after consent.
  See [Firebase initialization](https://firebase.google.com/docs/reference/android/com/google/firebase/FirebaseApp) and
  [messaging setup](https://firebase.google.com/docs/cloud-messaging/android/get-started).
- Call PushOptions() in both settings screens. Call PushAlerts.wake(context) after filtering new camera events.
- Call PushAlerts.unregister(context) before clearing sign-in credentials and outside the account lock.
  Sign-out clears local consent. Enable push again after signing in.
  Offline removal can fail. The phone ignores later wakes and attempts token deletion before reuse.

## Delivery and Privacy

Only AccountConfig.configured supplies the HTTPS service address. Requests use the Auth0 bearer from pushAccessToken(context).
The client rejects redirects. The viewer registers a random device UUID and Firebase token at POST /v1/push/register.
Token changes and daily renewal reuse the UUID. POST /v1/push/remove sends only the UUID.
Returning to **People and motion** queues immediate renewal for a signed-in viewer with push enabled.
The camera sends only `{"eventId":"<random UUID>"}` to POST /v1/push/wake.
Each retry uses the original UUID. The service learns activity timing.
Use data-only Firebase messages with perch=wake. Never include notification payloads or camera data.

One failed wake queues up to three network-connected retries with 10-second linear backoff.
Further events share that pending wake for up to 90 seconds. Each retry checks the original consent,
camera role, away setting, sign-in and expiry. Turning push off cancels work and invalidates the consent UUID.
Android can delay work past expiry. A lost response can cause a duplicate.

The camera limits successful sends to one per 30 seconds. The viewer suppresses repeated wakes and recent active alerts
on the alerts channel for 30 seconds. A direct alert arriving later can still appear.
People-only and disabled viewer alerts suppress generic wakes. Delivery is best effort.

## Checks

PushPolicyTest covers role consent, filters, duplicates, retry expiry, UUID reuse, alert renewal, account changes and request bodies.
On test phones, check token rotation, offline retries, sign-out during backoff and receipt after process restart.

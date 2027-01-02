# Perch 2.0 beta 77

This is a private Android test build. Use it on a spare phone first. Keep your original recordings and pairing codes.
Install the same APK on the camera and viewer. Install over version 1.3 or an earlier beta to keep app data.
Android can refuse an older APK after an upgrade. Uninstalling removes local recordings and recovery settings.

## Full recording quality

In 2.0.0-beta79 (83), Perch asks the camera for exactly the quality you chose before it accepts a lower one.
Before, some phones saved 720p clips while Perch showed 1080p. Update the camera phone.
The quality that viewers show is now the real size of the recording.

## Smoother live video

In 2.0.0-beta78 (82), the camera phone copies the colour of live frames a whole row at a time.
Before, some phones sent only 8 to 10 frames per second. Update the camera phone. Recordings are not changed.

## Viewer settings privacy

Update the Android viewer to 2.0.0-beta77 (81).
Open **Settings** and select a camera. Perch waits for the camera to confirm owner access.
You can still remove the camera from this viewer while offline or signed out.

If the camera signs you out or stops confirming your owner role, Perch clears the private settings.
This includes greeting choices, family codes, access history and pending changes that need confirmation.
Perch also closes Messages or Recordings if you opened them from these settings.
Replacing a pairing closes the old pages, even when the camera ID stays the same.
After a refusal, reopen the camera settings when you have owner access again.

A temporary connection loss keeps the last confirmed settings on an open owner page.
Wait for reconnection before making changes. Perch does not queue changes while offline.
Settings and recordings on the camera phone work as before.

## Viewer message privacy

In 2.0.0-beta76 (80), the Android viewer added access checks for Messages.
The viewer checks owner access while **Settings > Messages** stays open, even after the list loads.
If the camera signs you out or denies owner access, the viewer closes Messages.
It stops voice playback and recording on the viewer and discards unsaved drafts.
Removing or replacing the pairing also closes Messages, even if the camera ID stays the same.

A temporary connection loss keeps your drafts while the page stays open for the same pairing.
This change does not affect Messages on the camera phone or the **Say** panel in live view.

## Family event playback

In 2.0.0-beta75 (79), the camera phone selects the clip for an event before it checks family access.
If the clip is private, family viewers see the event without a video link or clip details.
Previously, Perch could link to older shared footage when clips overlapped or ended within one second of the event.
Owners can still play the private clip. Family viewers can still play shared clips that match their events.

## Pausing recording

In 2.0.0-beta74 (78), pausing clears the recording timer, sound indicator and current clip status immediately.
Android can still take time to finish the file. Live video detection can continue during the pause.
Late motion, person, delivery or sound results cannot turn a quiet paused file into a shared clip.
They cannot mark a new clip after you resume recording or reconnect the camera.
During uninterrupted recording, pending results can mark the next file and keep eligible footage from the previous file.

Pausing recording also pauses sound monitoring.
During uninterrupted recording, Perch can send a sound alert between files and mark the next file when it starts.
These alerts share a 60-second limit per sound category with alerts during recording retries and storage waits.
This limit does not block the first sound alert with a clip.

Perch keeps activity it confirmed before the pause, including eligible footage just before the event.
If stopping fails, Perch keeps a quiet motion clip for the owner only and skips automatic backup.
When you stop the camera during recording, Perch still waits for pending video detection results.

## Recording rollover recovery

In 2.0.0-beta73 (77), Perch limits retries when CameraX throws an error while ending a clip.
This can happen after 30 seconds without activity, after 10 quiet seconds following activity, or when recording modes change.
CameraX still enforces the maximum clip duration, even if status updates stop.

Perch logs the first rollover failure for each clip. It retries on status updates after waits of 1, 2 and 4 seconds.
It measures these waits with the phone's elapsed time. Each clip gets at most three retries.
New activity cancels an idle or quiet stop. A later mode change or duration limit cannot restore the old timer.
If a mode change already requires a stop, activity cannot cancel it.
The timer continues if the clip becomes quiet before the original mode returns.
Cancellation does not restore used retries.

Perch checks pending stops when it receives settings changes, recording updates or camera health checks.
It uses the last activity time to find when the clip became quiet again.
Perch can miss a mode change that reverses between checks. It can also receive the duration update late.
If activity interrupted a pending stop between checks, Perch starts the timer again.
It uses the earlier of two times when both apply.
These are the start of the new quiet period and the first observed mode change or duration limit.

Every 5 seconds, the camera health check looks for a stop that remains due for more than 15 seconds.
It can reopen the camera even if the recording time still advances.
Repeated repairs can delay the next attempt by 30, 60 or 120 seconds.
A working preview cannot shorten that delay while the stop still fails.
A restart can interrupt video or leave a gap. Pausing recording prevents an automatic recording restart.
If the restart also fails to stop a quiet motion clip, Perch keeps the recovered clip for the owner only.
It skips automatic backup for that clip.

## Web viewer notifications

In 2.0.0-beta72 (76), each open viewer tracks up to eight active system notifications in memory.
A repeat of the same camera event replaces its notification. A ninth notification replaces the oldest one.
Perch does not save a separate list of camera names, event details or tags for notification cleanup.

Removing or replacing a pairing closes only its notifications. Reconnecting the same pairing keeps them.
Changing accounts or signing out clears the viewer's system notifications.
Turning off background notifications or changing the alert filter also clears them.
The viewer tries to close them when it stops. Old clicks cannot open a camera in the viewer.

Viewer tabs at the same site share saved alert settings.
Each save includes a random revision so tabs can distinguish repeated choices. Older settings still work.
Clearing these settings restores **People only** with background notifications off.
If the browser blocks storage, each tab keeps its current settings in memory.

The viewer checks permission before each system notification.
If permission expires or the browser cannot create a notification, that viewer stops sending system notifications.
Enabled in-page alerts still work. The failure does not change the saved switch or other tabs' settings.
To retry, allow notifications in the browser. Then turn on background notifications in Settings.
Reloading the viewer also checks the saved switch and browser permission.
A late permission reply cannot undo a newer choice or enable notifications after you close Settings.

System notifications can show the camera name and event details.
The browser can refuse to close them. Closing the tab or a crash can also prevent cleanup.
Perch cannot erase notification history or clear notifications on another device.
Dismiss any remaining notifications before you share the device.

## Web viewer pairing changes

In 2.0.0-beta71 (75), removing a camera or changing its code, port or service ends the old connection.
Changing accounts also ends the previous account's connections.
The viewer cancels pending requests and ignores old controls and replies, even after you add the same camera again.
It cannot recall commands the camera already received.

The viewer stops live video and talk. WHEP is the protocol that starts and ends these sessions.
The viewer can still close the original WHEP session on the original network.
A remote tunnel allows up to two seconds for this cleanup and blocks other requests.
After a browser network change, the viewer skips local session cleanup as in beta 70.

A name change or address list update keeps a working connection if its address is still listed.
Other cameras stay connected.
Alerts and message drafts survive a reconnect to the same pairing.
Removing a pairing clears its event list and closes its open clip, even if you add the same code again.

## Web viewer network changes

In 2.0.0-beta70 (74), the web viewer stops using local camera addresses when the browser reports offline or online.
It cancels local requests and closes local video and talk sessions, even in a hidden tab.
It skips session cleanup requests to the old address. The camera expires those sessions on its own.
An open remote tunnel stays connected. Switching tabs alone does not require another identity check.

With WebCrypto, the browser's cryptography feature, the viewer asks each local address for fresh proof of camera identity.
This includes cameras that work only at home. The viewer sends the camera code only after the check succeeds.
Bring a hidden tab back into view to reconnect. Start talk again if needed.

On plain HTTP without WebCrypto, local access pauses after either event.
Reconnect to your trusted camera network. Then reload the page.
Reloading starts a new session and can send saved codes without proof. Use plain HTTP only on a trusted network.

Browsers may switch networks without reporting either event. The viewer cannot detect those switches or a reassigned address.
It cannot bind requests to a particular network or recall data already sent.

## Android viewer network changes

In 2.0.0-beta69 (73), the Android viewer checks the camera again when Android changes the default network.
This applies even when both networks use the same IP address.
Perch uses the same Android network for the identity check and subsequent local requests.
On a stable network, status checks and controls reuse that proof.
Without a default network, Perch skips local network addresses.
The camera phone can still view its own clips. The remote tunnel remains available when connected.

Android's VideoView can retry or seek on its own. It cannot select the verified network.
For local network clips, Perch gives VideoView a temporary address on the viewer phone and no camera code.
Perch checks the route for each new request and forwards only the requested clip.
The viewer checks playback every 200 milliseconds and tries to resume near the last position after a switch.
Buffered video may continue briefly. If playback fails, select **Retry** after the camera reconnects.
A transfer already in progress can finish on its original network. Restart an interrupted download.
This check depends on Android reporting network changes.
It cannot detect another device taking the same address on an unchanged network.

## Siren

The siren uses Android's alarm volume. A new Start resets the countdown.
Stop cancels pending starts. Service shutdown also blocks late requests.
If playback fails, Perch turns off the siren and tries to release the player.
Perch raises the alarm volume to maximum. At cleanup, Perch can detect only a different final level.
If you leave the volume at a different level, Perch keeps it.
If you return to maximum, Perch restores the original level.
Perch skips restoration if it cannot read the current level. Persistent Android errors can prevent restoration.

## Speaker Volume

Calls and announcements continue if Android refuses access to media volume or reports an invalid range.
Perch leaves muted media alone. It rounds half steps up. For example, 58% of 25 gives level 15.
If Android fails to confirm the new level because of a read error, Perch retries the read once.
Overlapping listeners share one call and one volume setting.
When the last one ends or the service stops, Perch checks the volume again.
It restores the previous level only if it confirmed the change and the volume still matches its setting.
If you change the volume to a different level, Perch keeps your change.

When listening or talking starts, Perch interrupts earlier playback and blocks automatic announcements.
It checks queued requests before preparation and checks again before speech or recorded audio starts.
You can still use **Say** or **Play** while listening. That permission applies only to the current call.
When a new call replaces the previous call, Perch stops playback from the previous call.
Perch ignores delayed speech completion and error reports from earlier requests.

## Camera Notifications

If Android cannot create, show or clear the resume notice, Perch still attempts hands-free opening when enabled.
Recording recovery, cleanup and camera reclaim also continue.
If a status update fails, Perch still sends its recovery heartbeat and tries the next scheduled update.
Android still requires the initial foreground notification.

If a camera notification fails, Perch keeps recording and keeps the saved event. Later alerts can still arrive.
If the picture fails or makes the notification too large, Perch tries once more with text only.

## Viewer and Backup Notifications

The viewer keeps monitoring if Android rejects a status update or offline warning.
After a temporary failure, the viewer waits 30 seconds before retrying the offline warning once.
It skips the retry if the camera reconnects or Android denies permission.
If Android blocks the initial foreground service start, the viewer stops even if the resume notice fails.

**Drive on this phone** and camera backup settings now stack **Sign in again** above **Disconnect Drive**.
Both buttons fit a 320 dp screen at twice the normal text size.

Tap a Drive warning to open Drive settings for this phone. Unlock the viewer first if prompted.
You can also select **Drive on this phone** in viewer Settings or on the first camera setup screen.
Use **Sign in again** or **Disconnect Drive** without switching roles. Paired cameras keep their own settings.
Turning on uploads or changing the network rule while uploads are on schedules another check for queued clips.
Perch waits for an unmetered network when **Only on Wi-Fi** is on.

After you switch to viewer mode, Perch can show the viewer status and a Drive warning together.
Updating or stopping viewer alerts keeps the Drive warning visible. Clearing the warning keeps the viewer status visible.

## Drive Sign-In

In 2.0.0-beta63 (67), disconnecting or switching Drive accounts stops old backup runs from changing backup status.
This includes storage usage, upload results and cleanup warnings.
This protection also applies when you sign in again with the same account.
Old runs cannot post or cancel Drive notifications for the new session.
A successful upload clears the Drive warning even if Android cannot identify the network immediately afterwards.

Perch opens the Google permission screen at most once per sign-in. The account picker is separate.
If Google still requests permission after approval, Perch stops. Start sign-in again to retry.

Both phones disable **Disconnect Drive** during sign-in. Late Google results cannot undo a disconnect or replace a newer sign-in.

If Google Drive requires sign-in during cleanup or the final storage check, Perch stops and asks you to reconnect.
This also works when no recordings need an upload. Perch skips retries and further deletions for this run.

## Backup retries

From 2.0.0-beta62 (66), Perch stops the run if Android cannot determine whether the network is metered.
This applies when **Only on Wi-Fi** is on and the backup settings and account still match.
WorkManager retries up to 8 times. A confirmed metered connection does not trigger this retry.

If the recording database fails during backup, Perch stops the run and schedules up to 8 retries.
The next successful cleanup clears the temporary warning, even when no recordings need an upload.

## Drive cleanup

Before asking Drive to remove an expired file, Perch updates all matching backup records together.
This avoids loading every uploaded recording for each file. It leaves unrelated records unchanged.
If the database rejects the update, Perch stops before requesting removal of that file.

## After a Drive copy expires

The camera counts remaining phone copies as local only. It does not queue them again.
Only pending and active uploads count as recordings to save.
Perch requires an uploaded status and a valid Drive file ID before it applies delete-after-upload.
A valid ID does not prove that someone has kept the remote file.
The storage limit and low space rules can still remove the oldest local files.

## Camera backup count

The camera checks all recording entries when it shows the Drive backup count.
Clips older than the newest 1,000 entries still count if they remain on the phone.
The camera counts owner-only clips separately. It excludes them from the backup queue.

## Owner recording list

The phone and browser show "Owner only" on recovered motion clips that Perch cannot confirm.
These clips stay on the camera. Automatic Drive backup skips them.
Download a copy before the camera reaches its storage limit.
Update the camera and viewer together. Earlier camera versions do not send this label.

## Quiet clips

When Perch cannot delete a quiet clip, it saves a private marker to exclude that clip from backup.
If it cannot save the marker, it tries to move the clip outside the recording list.
The file can still use phone storage.
If Android stops Perch before it finishes, recovery keeps unconfirmed motion clips on the camera.
Only the owner can view these recovered clips. Perch excludes them from automatic Drive backup.
This also applies if a motion clip loses its database entry. The normal storage limit still applies.
This change applies to new discard decisions. It does not identify older quiet clips.
Changing modes requests a stop at the next recording status update.
Perch uses the starting mode to decide whether to keep that clip.
Switching to continuous recording no longer saves earlier quiet footage unless it shows the start of activity.

## Recording list recovery

If the camera cannot confirm a new clip in the database, it checks the exact file path.
It retries after 1, 3 and 10 seconds. A confirmed entry can trigger immediate backup.
The camera leaves unconfirmed files for later recovery. Closing the app ends these short retries.

## Camera recovery

If Perch requests recording for 30 seconds without a camera connection, it shows **Camera unavailable. Not recording.**
The camera screen and the existing Android notification show this message.
From 2.0.0-beta59 (63), paired owners also see the warning in Android and web live views, Wall and camera health.
The warning appears even if the picture freezes. Owners can still use the controls.
Family viewers receive no warning. Perch sends no new alert.
A failed reconnection counts even if Perch still shows the last video quality.
If reconnection fails during a pause, the 30-second wait starts when you resume recording.
The warning clears when Perch connects the camera successfully, starts recording or you pause recording. **Stop** cancels the wait.
The warning does not check individual clips or change camera retries.

From 2.0.0-beta60 (64), the camera phone shows **Not recording** after 60 seconds without recording.
The timer runs only while the camera is fully connected and recording is on in settings.
It also covers gaps after a successful recording. Short gaps between files do not trigger a warning.
In beta60, only the camera screen and the existing Android notification show this warning.
From 2.0.0-beta61 (65), owners also see **Not recording** in Android and web camera health.
The live status line can show the same warning while video and controls stay available.
Family viewers do not receive this warning. Older cameras keep their usual standby labels.
Recording, pausing, stopping or losing the camera connection clears the warning and resets the timer.
A lost connection uses the separate 30-second camera warning. Retry and storage rules stay the same.

If CameraX cannot provide the camera at startup, Perch tries again after 1, 2, 4, 8 and 16 seconds.
It then waits 30 seconds between attempts. These retries continue for reported failures.
In beta 57, Perch also retries if CameraX gives no answer for 30 seconds.
After the retry delay, Perch checks for a late answer before requesting another provider.
Perch allows two replacements for timeouts per camera engine. It then checks the current request once per second.
CameraX can return the same pending request each time. Perch never cancels it.
Perch ignores results from replaced requests. If CameraX never responds, the camera can still stay offline.
When CameraX responds successfully, Perch starts the camera health check once.
Perch applies the recording setting after Android accepts the foreground service.
Recovery and repeated starts respect **Pause**. **Stop** cancels recovery.
Camera startup, binding and recording each have a separate retry timer.

Perch binds the camera when it connects the preview, recording and analysis functions to the camera.
Only binding failures use this 5-second retry timer.
Restarting or switching cameras tries immediately. A failed attempt keeps the original retry time.
Opening the camera or stopping the camera service cancels the retry.
While recording is paused, Perch still restores the preview. Recording stays paused.

### Test Restart and Switch on a Phone

1. Use a viewer paired with the owner code. Open the live picture. Select **More**.
2. With recording on, select **Camera > Restart**. Confirm **Restart**.
3. Check that the picture returns and recording continues.
4. Select **Front or back camera > Switch**. Check that the picture changes and recording continues.
5. Select **Recording > Pause**. Restart the camera again. Then switch cameras again.
6. Check that the picture returns after each action and recording stays paused.
7. Select **Recording > Paused. Resume**. Check that recording resumes.

## Recording startup recovery

If Android rejects a recording before the first frame, Perch clears the failed attempt and schedules another.
The first retry waits 1 second. Repeated failures double this delay up to 30 seconds.
Every third consecutive setup failure can reopen the camera before another attempt.
If enabling sound fails, Perch tries a fresh video-only recording and checks sound again on the next segment.
Pausing or stopping the camera cancels a pending retry.
These retries do not unlock the phone or restore missing permissions.

## Visitor recordings

The camera saves each new visitor message in its own private audio file.
Changing the clock cannot make a new recording overwrite an earlier message.
Perch upgrades the database to version 5 and keeps existing recordings at their original paths.
Older builds cannot read version 5. Keep a backup before upgrading.

## Snapshot protection

Each new alert picture gets its own private file, even when two events have the same type and timestamp.
The camera writes the picture before saving its path. A failed write still allows a text alert.
If the database result is uncertain, Perch keeps the picture until normal cleanup.
Existing pictures and their saved paths stay unchanged.

## Alert connection recovery

The camera sends saved events to live alert streams in database ID order.
This prevents a later ID from hiding an earlier event when alerts arrive together.
The camera no longer drops events when its former 32-event buffer fills.
The camera checks viewer access before queueing alerts and again before writing them.
It cannot withdraw data already sent. A camera or network failure can still interrupt delivery.

Each viewer can have 100 alerts waiting on the camera.
If another alert arrives while that queue is full, the camera closes only that stream.
The Android viewer reconnects and checks recent history. It groups missed alerts into one notification.
Other viewers keep receiving alerts.

The viewer checks for missed alerts as soon as the camera accepts a connection.
After a disconnect, the viewer waits for a heartbeat or a valid event before clearing the offline warning.
On a quiet camera this can take 50 seconds. Empty replies no longer restart the warning timer.
If the 2-minute warning comes due during this check, Perch allows that connection up to 60 more seconds.
If the stream closes, the extra wait ends immediately.
After 5 consecutive lines without a heartbeat or a valid event, the viewer reconnects.

The Android viewer limits each alert line to 64 KiB and waits up to 120 seconds for a complete line.
A partial line cannot trigger a notification. Perch reconnects after a broken stream and checks for missed events.
A healthy stream can stay open for longer than 120 seconds. The camera sends a keepalive every 50 seconds.

## Recovery from slow responses

The Android viewer limits how much data it reads for camera status, settings and lists.
A stalled request now expires even if the camera keeps sending a few bytes.
Each camera address gets its own deadline. Finding another address can take additional time.
Live video, ongoing alert connections and clip downloads keep their existing time limits.

## Event photos

The Android viewer processes up to two event photos at once, one per camera.
It cancels a stalled photo download after 6 seconds. Time waiting for a slot is separate.
It limits each download to 2 MiB and scales wide and tall photos to fit.
The Day screen keeps its photo cache only for the current day and camera access.
If a photo is too large or invalid, Perch can still show the event and send a text alert.
These limits do not affect your original recordings.

## Private playback

The Android viewer now plays voice previews and visitor messages from memory.
It no longer writes a shared playback file. Older versions may have left one in the app cache.
The viewer limits downloaded voice messages to 1 MiB. This does not change video downloads.
Tap **Stop** to cancel a pending voice request. Selecting another message cancels the previous one.

## Voice drafts

If the camera refuses a recording, the Android viewer keeps the audio and name in this panel.
Tap **Back to list** to check saved messages or make room.
Tap **Open voice draft** to return to your recording.
If the camera did not confirm the save, refresh the list before you retry.
Another attempt can create a duplicate. Select **Discard** if the message already appears.
A temporary connection loss keeps the open Say panel and draft available.
Leaving the panel, losing owner access or changing cameras loses an unsaved draft.
The same panel also warns before you retry identical text after an uncertain save.
Closing the panel clears these warnings. Always check the list after a lost reply.

## Saved message recovery

Install beta 23 on both phones. Perch now checks that it saved the message list before it confirms a change.
If replacement fails, Perch keeps the previous list and the original voice recordings.
If Perch cannot read the list, it refuses changes to protect existing messages.
Automatic greetings stop while the list is unreadable.
Camera settings show a warning if Perch cannot read the list. You can still change other settings.
Check free space on the camera phone. Do not clear app data.
Open Messages and tap **Refresh list**. A storage error stops repeated requests on this screen.
After a failed save, refresh the list before trying again. A final storage check can fail after the list changes.
The next change checks for unfinished saves. Perch only removes an unfinished recording after verifying file ownership.
The camera needs private storage that supports atomic file replacement.
This update cannot restore messages that an earlier build already lost.

## Connection privacy

Install beta 21 on both phones. The Android viewer uses local guidance when a camera action fails.
The viewer does not show arbitrary server replies or network errors.
The camera omits exception text from recording service and alert logs.

Perch confirms message changes before it reloads the list.
If the list fails to load, tap **Refresh list**. This does not send the message again.
The camera stores up to 30 messages. Delete one to make room when the list is full.

Beta 20 added the following protections. Perch omits camera IDs, request paths and raw errors from connection logs.
The stream publisher reports failures without showing the remote server response.
This change applies to new Perch logs. It cannot change earlier logs or logs from other software.

## Backup privacy

Beta 19 keeps the backup failure indicator when you upgrade.
When Perch reads the backup status, it replaces private error details with a fixed message.
If the phone cannot save that change, Perch retries while it runs. Old details can remain until writing succeeds.
When Drive cleanup succeeds, Perch clears the cleanup warning even if no clips need uploading.
It keeps separate warnings for failed uploads, sign-in problems and a full Drive.
It keeps the last sync time, storage usage and sign-in status.
Camera and storage logs omit recording file names. This update cannot change earlier Android logs.

## Browse saved recordings

Install beta 22 on the camera phone. Use your owner code on the Android viewer or the bundled web viewer.
For the web viewer, open the camera phone's local page on your trusted network.
The browser holds a video in memory. Use the Android viewer for clips over 300 MiB.
Updating the phone does not update a separately hosted viewer.
Open the camera settings and select **Recordings**. The list includes recordings without matching alerts.
Open a recording to play or download it. Perch can also open a Drive link when only the backup remains.
Drive access still requires the correct Google account. Recovered recordings may be incomplete.
This list only covers indexed videos. It cannot browse other folders or delete files.

## Stopping and restarting

If speech or a server fails to stop, Perch still tries to stop recording and finish the last clip.
It also tries to release the wake lock, cancel background work and restore the speaker volume.
If the app fails to receive the stop notice, Perch still asks Android to stop the service.
Even if camera shutdown fails or times out, Perch still stops external streaming and starts closing viewer calls and the microphone.
Perch releases the speech engine even if shutdown interrupts voice startup.

Stopping the camera cancels pending recording retries.
A delayed camera startup cannot reopen a stopped session or interrupt the next session.
Perch still processes the final clip when Android finishes writing it.
If Android reports a camera shutdown error, Perch continues cleanup so the service can release its wake lock.
The wake lock keeps the phone awake during recording.
Perch remembers a failed stop during a pause or camera restart until Android finishes that clip.
A later recording cannot use a private clip as shared footage before motion.
If stopping or checking the last clip fails, Perch keeps footage it would otherwise discard.
Only the owner can view that recovered clip. Perch skips automatic backup for it.
Normal saves, including footage just before motion, keep their usual sharing and backup settings.
Pausing cancels the scheduled retry for low storage. Resuming checks available space again.

## Camera recovery and remote control

Use the owner pairing code on your viewer. Open the live picture, then choose **More**.
Select **Camera > Restart** to reopen the camera. This can interrupt the picture for a few seconds.
The restart does not reboot the phone. The camera app must still be running and reachable.
Perch cannot unlock the phone, grant Android permissions or operate other apps.

Open **Camera health** in the viewer settings to check automatic restart attempts.
The count starts over when the camera service starts. Manual restarts do not count.
Check the live picture and the next clip to confirm recovery.

Every 5 seconds, Perch checks whether frame timestamps and recording time advance.
After more than 15 seconds without progress, it tries to reopen the camera.
It allows 120 seconds when Android reports a busy camera.
Repeated recording or camera failures delay attempts by 30, 60, then 120 seconds.
If only live frames stall, the delay increases from 1 minute to 15 minutes.
Pausing recording keeps live recovery active. Perch respects the pause after reopening.
A static scene with advancing timestamps does not trigger recovery.
Android must keep the camera service running for these checks to work.

## Private alerts

Enable **Settings > Lock viewer** on the viewer phone. Confirm with your device.
Tap a visitor message to open Day for its camera and local date after unlocking.
In 2.0.0-beta64 (68), Perch tries to clear old event and offline alerts when you enable the viewer lock.
If Android cannot clear all alerts, the lock stays on. Old alerts can still show details.
If Perch warns you, clear old Perch alerts manually from Android notifications.
Perch retries cleanup at the next app start if the lock stays on. It leaves unrelated notifications alone.
Perch cancels both camera alerts before removing a camera. If cancellation fails, the camera stays paired.
Clear old alerts manually, then try removal again. Perch encrypts failed notification tags for retry even with the lock off.
When you enable the lock, Perch uses these tags to clear alerts even if Android snoozed them.
Perch drops each saved tag when both alerts clear, even if another camera still needs cleanup.
If Perch cannot read the full camera list, it tries all available tags and keeps cleanup pending.
Perch blocks pairing changes, camera removal and automatic address updates to protect the original list.
You can still use valid pairings.

If Android cannot encrypt a failed tag, Perch keeps it in memory and saves only a pending count.
If Perch stops first, it cannot identify every snoozed alert. An empty notification list cannot prove cleanup.
After a removal or lock warning, dismiss old Perch camera alerts in Android. Dismiss snoozed alerts when they return.
If Settings > Viewer shows **I cleared the old alerts**, select it only after manual cleanup.
This confirms only missing tags. Perch still retries known failures at the next locked startup.
New alerts hide camera names and event details, even while the phone is unlocked.
Perch skips downloading alert pictures while the lock is enabled.
Tap the alert and unlock the viewer to check your cameras.

The setting applies to this viewer phone. It cannot recall prior alerts from Android notification history or another device.

In 2.0.0-beta65 (69), Perch retries an incomplete list once when the viewer appears after unlock.
With the lock off, Perch retries when you open the viewer or return from another app.
The first retry finishes before Perch shows the empty list or opens a camera alert.
If the camera is still missing, Perch keeps the latest Day or live request pending while the list remains incomplete.
A successful retry updates the viewer and running alert service without restarting Perch.
A failed retry keeps the previous cameras and alert IDs. The retry never writes to the saved list.

In 2.0.0-beta66 (70), an enabled viewer can show one **Perch alerts are off** notice after restart or update.
Perch shows it if it cannot read any pairing from an incomplete list or Android refuses to start monitoring.
Perch also checks the list when Android restarts the service. It monitors usable entries in a partial list.
Tap the notice to open Perch. Unlock the viewer if requested. Perch retries even if the viewer was already open.
The notice contains no camera details. Tapping it cancels any pending request to open a camera or settings.
Perch clears the notice when monitoring starts, you select **Nothing**, or it confirms an empty list.
Android can block the notice or prevent its removal. Open the viewer manually if needed.

In 2.0.0-beta67 (71), Perch clears the camera's event and offline notifications before changing its access code.
This includes switching from owner access to family access for the same camera.
If Android refuses cleanup, Perch keeps the old pairing. Clear old alerts, including snoozed alerts. Then try pairing again.
Using the same code to update a name or address does not require cleanup.
An old connection cannot use the new code, post alerts or mark events as seen after the switch.
This also applies if you immediately restore the original code or remove and add the same camera.
Perch keeps healthy connections when Android starts monitoring again. It restarts cancelled connections.

In 2.0.0-beta68 (72), the Android viewer checks the pairing before each camera request.
Changing the code or the Perch service ends the old link. Removing the camera also ends it.
Restoring the same code or adding the camera again creates a new link, even after a quick switch.
A late status reply cannot change the new pairing. Name and address updates keep the same link.
If the pairing changes while you choose a download location, open the clip again and restart the download.
A request already sent can finish. Perch tries to delete any partial download if the pairing changes.
The viewer now checks camera identity before sending a code to a saved local address, even without the Perch service.
Older camera versions without the hello check cannot connect this way. Update the camera phone before pairing again.
If the camera refuses the code, clip playback stops. Scan the camera code again to restore access.
Before closing a live session over Wi-Fi, Perch checks the camera again on the same Android network as the close request.
Perch skips the close request if it cannot use that network or confirm the camera's identity.

When you turn off the Perch service, the viewer keeps the camera's saved local addresses.
If the service was the only route and the camera reports no local address, the viewer keeps the last saved pairing.
It may still try the old service. Scan a new code when the camera has a local address.

## Interrupted backups

After an outage, one backup run can upload all waiting clips.
Perch skips extra Drive checks from queued clip jobs when no uploads remain.
Periodic backup checks and scheduled retries still run. They can finish cleanup after the last upload.

**Only on Wi-Fi** uses Android's unmetered network setting. A metered Wi-Fi connection also pauses backup.
Perch checks the current setting even for jobs queued before you changed it.
A request already in progress may finish. Perch checks again before sending the next part.
An interrupted clip stays pending for a later backup run. The next attempt may restart the file.

Install this update on the camera phone. Local cleanup now checks whether an upload has claimed each clip.
If Android cancels an upload, Perch returns the clip to the queue for a later attempt.
If Drive already confirmed the file, Perch saves that confirmation first.
Keep a local copy until you test recovery with your Drive account.

## Finding the right clip

Update the camera phone to improve clip selection for both viewers.
When recordings change files, Day keeps the event with the file that covers its time.
If the new file is still open, Day shows that recording is in progress.

## Recording time

Perch now uses the camera's recorded duration for each clip. It measures quiet periods using elapsed time.
Repeated clock readings no longer give two recordings the same file name.
The Day view still uses the phone's clock. A clock change during a recording can affect event matching.

## Space for recordings

The camera checks the space for the next file using the selected encoder and the clip length limit.
A 4K recording rolls over every 60 seconds or sooner. Selecting 30 minutes no longer reserves space for 30 minutes of 4K.
Keep at least 1 GiB free. Longer 1440p or 1080p recordings can need more.
Perch can still remove older local clips when space runs low or the storage limit applies.

## Alerts after reconnecting

Install beta 10 on the viewer phone. When Android reports a network change, the viewer restarts its alert connection.
This avoids waiting for the previous network to time out. The camera must be reachable from the new network.
After reconnecting, Perch checks the last six hours using the camera's clock.
It shows the latest matching event and a count of other missed alerts. It skips old history on first pairing.
If the first history request fails, the viewer retains the start time while that camera watcher keeps running.
A cancelled or failed notification can be retried on the next connection. Android notification settings still control delivery.
The viewer does not change the camera clock or the recorded times in Day.

## Backup recovery

Open **Settings** on the camera phone. Select **Encryption and recovery** and follow the [recovery guide](BACKUP_PROTECTION.md).
Perch checks the complete backup before asking where to save the MP4. Wait for **Recovered the MP4.**
Check the video before removing any original files.

## Family sharing update

Update the camera phone to beta 18 to keep Drive details out of shared events.
Family viewers with clip access can still watch recordings stored on the camera.
When a local clip expires, the family viewer cannot see whether a backup exists.
Updating the viewer alone cannot change what an older camera sends.

Install beta 11 on the camera phone to keep other viewers connected during a family code change.
Removing a code ends its live video, alert streams and downloads. Other family viewers and owner calls can continue.
This change does not give family members permission to call.

Install beta 2 or later on the camera phone. Removing a family code now stops ongoing downloads for that code.
The camera cannot remove data that reached a viewer before revocation.
To remove a code from the owner phone, open camera settings, then **Family and access history**.
Choose the person and confirm **Revoke**.

## Start here

1. Choose **Be a camera**. On an existing camera, check the preview and recording status.
2. Open **Add a viewer**. Use the owner code only for your own devices.
3. Choose **Watch my cameras** on the viewer. Scan the code. Open the live picture.
4. Walk through a selected zone. Open **Day** and play the clip. Check the backup queue.
5. Disconnect the viewer from home Wi-Fi. Check live video and talk before relying on remote access.

For a damaged screen use the [USB instructions](../README.md) and specify the APK with `-Apk`.
The device must already trust the computer. A USB mouse can help with permission prompts and Google sign-in.

## What changed

| Where | What to try |
| --- | --- |
| Camera settings | Choose detection zones, set greeting hours and check power settings. A possible delivery means the scene changed after a visit. It cannot identify a package. |
| Camera screen | Turn the screen black. Double-tap to return. This leaves the camera running. |
| Sound detection | Enable local recognition for barks, alarms and breaking sounds. Audio capture can pause during calls, recording or high temperature. Expect missed and incorrect detections. |
| Viewer | Check camera health and recent events. Try picture in picture, camera order and device unlock. Day summaries use event counts. |
| Sharing | Make a separate code for each person. Choose silent live video or video with clip access. Clips may contain recorded audio. Revoke the code when access ends. |
| Web viewer | Arrange cameras, scrub the timeline and compare up to four synchronized clips. Different phone clocks can affect alignment. |

## Before leaving a camera unattended

- Enable **Alerts away from home** for remote monitoring. This uses battery and data. Check a real notification with the viewer locked.
- The private build uses the existing connection service. Some networks need a relay. Confirm a call from a different network.
- If you use Drive, follow [Google sign-in](GOOGLE_DRIVE_SETUP.md) and try a download. [Encrypted backups](BACKUP_PROTECTION.md) require a separate recovery code. Test recovery before enabling automatic cleanup.
- The public service, account login, Firebase alerts and test subscriptions require [separate configuration](../service/PUBLIC.md). They are off in the private APK.

## Validation

See [testing](TESTING.md). Local simulations measure behavior under test conditions. They do not predict capacity for a million users.
Real phone cameras, overnight heat, audio quality, Google Drive and live providers still need field tests.

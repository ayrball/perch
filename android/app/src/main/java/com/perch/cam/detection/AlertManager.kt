package com.perch.cam.detection

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.TransactionTooLargeException
import android.util.Log
import androidx.core.app.NotificationCompat
import com.perch.cam.MainActivity
import com.perch.cam.PerchApp
import com.perch.cam.R
import com.perch.cam.data.AlertDao
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.PerchPreferences
import com.perch.cam.util.PermissionHelper
import com.perch.cam.util.formatBytes
import com.perch.cam.voice.VisitorFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

class AlertManager(
    private val context: Context,
    alertDao: AlertDao,
    private val preferences: PerchPreferences = PerchPreferences(context),
    onSaved: ((AlertEvent) -> Unit)? = null
) {
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val motion = Occurrence()
    private val objects = ObjectKind.entries.associateWith { Occurrence() }

    private val saver = AlertSaver(alertDao::insertAlert, onSaved)

    internal class AlertSaver(
        private val insert: suspend (AlertEvent) -> Long,
        private val onSaved: ((AlertEvent) -> Unit)?
    ) {
        private val mutex = Mutex()

        suspend fun save(event: AlertEvent) {
            persist(event)
        }

        suspend fun saveVisitor(
            at: Long, seconds: Int, reserved: VisitorFiles.Reserved, notifySaved: suspend (AlertEvent) -> Unit
        ) {
            val event = AlertEvent(
                type = AlertType.MESSAGE, title = "Message from a visitor", description = "$seconds seconds",
                timestamp = at, visitorFileName = reserved.file.name
            )
            if (!persist(event, reserved::discard)) return
            currentCoroutineContext().ensureActive()
            notifySaved(event)
        }

        suspend fun save(event: AlertEvent, snapshots: SnapshotStore, jpeg: ByteArray) {
            currentCoroutineContext().ensureActive()
            val file = snapshots.write(jpeg)
            persist(event.copy(snapshotPath = file?.absolutePath)) { file?.discardSnapshot() }
        }

        // Keep each insert and its synchronous announcement together in database ID order.
        private suspend fun persist(event: AlertEvent, cleanup: (() -> Unit)? = null): Boolean {
            var saved = false
            var discard = true
            try {
                mutex.withLock {
                    currentCoroutineContext().ensureActive()
                    saveAlert({
                        // Once insert starts, even a cancellation can follow a committed row.
                        discard = false
                        insert(event).also { discard = it <= 0 }
                    }) { id ->
                        if (id != null) {
                            saved = true
                            try {
                                onSaved?.invoke(event.copy(id = id))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                Log.w(tag, "Could not announce alert")
                            }
                        }
                    }
                }
            } finally {
                if (discard) cleanup?.invoke()
            }
            return saved
        }
    }

    private var lastStorageAlertTime = 0L

    companion object {
        private const val tag = "Perch:AlertManager"

        /** A database failure still permits a notification. Cancellation stops delivery. */
        internal suspend fun saveAlert(insert: suspend () -> Long, deliver: (Long?) -> Unit) {
            val id = try {
                insert().also { check(it > 0) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.e(tag, "Could not save alert")
                null
            }
            currentCoroutineContext().ensureActive()
            deliver(id)
        }

        internal suspend fun <B, T : Any> deliverNotification(
            allowed: () -> Boolean,
            builder: () -> B,
            buildPicture: ((B) -> T?)?,
            buildText: (builder: B, onlyAlertOnce: Boolean) -> T,
            post: (T) -> Unit
        ) {
            val scope = currentCoroutineContext()
            fun canPost(): Boolean {
                scope.ensureActive()
                val permitted = allowed()
                scope.ensureActive()
                return permitted
            }

            try {
                if (!canPost()) return
                var onlyAlertOnce = false
                if (buildPicture != null) {
                    val base = builder()
                    val picture = try {
                        buildPicture(base)
                    } catch (e: Exception) {
                        if (!canRetryWithoutPicture(e, posted = false)) throw e
                        null
                    }
                    if (picture != null) {
                        if (!canPost()) return
                        try {
                            post(picture)
                            return
                        } catch (e: Exception) {
                            if (!canRetryWithoutPicture(e, posted = true)) throw e
                            // Android may already have sounded the alert for this ID.
                            onlyAlertOnce = true
                        }
                    }
                    // Start fresh so neither the icon nor the picture style can survive.
                    if (!canPost()) return
                }
                val text = buildText(builder(), onlyAlertOnce)
                if (!canPost()) return
                post(text)
            } catch (e: Exception) {
                // Also propagate cancellation or fatal errors wrapped by Android.
                notificationCauses(e)
                scope.ensureActive()
                Log.w(tag, "Could not show camera notification")
            }
        }

        // Android can wrap a rejected oversized transaction. Other post failures
        // may have reached the system already, so never repeat them.
        private fun canRetryWithoutPicture(failure: Exception, posted: Boolean): Boolean {
            val causes = notificationCauses(failure)
            return causes.none { it is SecurityException } &&
                (!posted || causes.any { it is TransactionTooLargeException })
        }

        private fun notificationCauses(failure: Exception): List<Throwable> {
            val causes = generateSequence<Throwable>(failure) { it.cause }.take(16).toList()
            for (cause in causes) {
                if (cause is CancellationException || cause is Error) throw cause
            }
            return causes
        }

        private const val STORAGE_ALERT_COOLDOWN_MS = 30 * 60_000L
        private const val ID_MOTION = 1001
        private const val ID_OBJECT = 1002
        private const val ID_MESSAGE = 1006
        private const val ID_DELIVERY = 1007
        private const val RECOGNISE_MS = 2_500L
        private const val ID_STORAGE = 1003
        private const val ID_OFFLINE = 1004

        /** Where alert snapshot JPEGs live (app-private, never in the recordings folder). */
        fun snapshotDirectory(context: Context): File = File(checkNotNull(context.filesDir), "snapshots")
    }

    /**
     * Something moved. It waits a moment before it becomes an event: when a person, pet or vehicle
     * is recognised meanwhile, that is the event, and nobody gets two for one visit.
     * [snapshot] only runs when the alert is due, on the caller's thread.
     */
    fun onMotion(snapshot: () -> Snapshot?) {
        val now = System.currentTimeMillis()
        val event = motion.seen(now) ?: return
        if (objects.values.any { it.seenWithin(now, 30_000L) }) return
        val picture = takeSnapshot(snapshot)
        coroutineScope.launch {
            delay(RECOGNISE_MS)
            if (objects.values.any { it.seenWithin(now + RECOGNISE_MS, RECOGNISE_MS) }) return@launch
            raise(
                AlertEvent(type = AlertType.MOTION, title = "Motion", description = describe(event, "Something moved"), timestamp = now),
                picture, ID_MOTION, silent = event == Occurrence.Event.ONGOING || preferences.settingsFlow.value.alertsPeopleOnly
            )
        }
    }

    /** A person, pet or vehicle came into view, or is still there. */
    fun onObjects(kind: ObjectKind, count: Int, snapshot: () -> Snapshot?) {
        val now = System.currentTimeMillis()
        val event = objects.getValue(kind).seen(now) ?: return
        val picture = takeSnapshot(snapshot)
        val (type, title) = when (kind) {
            ObjectKind.PERSON -> AlertType.PERSON to if (count == 1) "Person" else "$count people"
            ObjectKind.PET -> AlertType.PET to if (count == 1) "Pet" else "$count pets"
            ObjectKind.VEHICLE -> AlertType.VEHICLE to if (count == 1) "Vehicle" else "$count vehicles"
        }
        coroutineScope.launch {
            raise(
                AlertEvent(
                    type = type, title = title, description = describe(event, "In view of the camera"), timestamp = now,
                    faceCount = if (kind == ObjectKind.PERSON) count else 0
                ),
                picture, ID_OBJECT, silent = event == Occurrence.Event.ONGOING ||
                    (kind != ObjectKind.PERSON && preferences.settingsFlow.value.alertsPeopleOnly)
            )
        }
    }

    fun onPossibleDelivery(snapshot: () -> Snapshot?) {
        val event = AlertEvent(
            type = AlertType.MOTION,
            title = "Possible delivery",
            description = "Something stayed in the delivery zone after a person left. Check the picture."
        )
        val picture = takeSnapshot(snapshot)
        coroutineScope.launch {
            raise(event, picture, ID_DELIVERY, silent = preferences.settingsFlow.value.alertsPeopleOnly)
        }
    }

    private fun describe(event: Occurrence.Event, text: String) =
        if (event == Occurrence.Event.ONGOING) AlertEvent.ONGOING else text

    fun onSound(label: String) = report(AlertType.MOTION, label, "Possible sound detected on this camera", System.currentTimeMillis(), silent = preferences.settingsFlow.value.alertsPeopleOnly)

    fun onGreeted(said: String) = report(AlertType.GREETING, "Greeting played", said, System.currentTimeMillis())

    // The recording coroutine already runs on IO. Enter persistence without a dispatch gap.
    internal suspend fun onVisitorMessage(at: Long, seconds: Int, reserved: VisitorFiles.Reserved) {
        saver.saveVisitor(at, seconds, reserved) { event ->
            sendNotification(ID_MESSAGE, event.title, event.description, null, alwaysNotify = false)
        }
    }

    private fun report(type: AlertType, title: String, text: String, at: Long, silent: Boolean = true) {
        coroutineScope.launch {
            raise(AlertEvent(type = type, title = title, description = text, timestamp = at), null, ID_MESSAGE, silent = silent)
        }
    }

    /** Recording is paused because there is not enough room for another segment. */
    fun onStorageFull(freeBytes: Long, requiredBytes: Long) {
        val now = System.currentTimeMillis()
        if (now - lastStorageAlertTime < STORAGE_ALERT_COOLDOWN_MS) return
        lastStorageAlertTime = now
        val detail = "Only ${formatBytes(freeBytes)} free, the next segment needs ${formatBytes(requiredBytes)}. " +
            "Recording resumes when space is freed."
        coroutineScope.launch { raise(
            event = AlertEvent(type = AlertType.SYSTEM, title = "Not recording: storage is full", description = detail, timestamp = now),
            snapshot = null,
            notificationId = ID_STORAGE,
            alwaysNotify = true
        ) }
    }

    /** The camera was not running for a while without being stopped (crash, kill, power loss). */
    fun onCameraWasOffline(downtimeMs: Long, endedAt: Long) {
        val minutes = (downtimeMs / 60_000L).coerceAtLeast(1)
        val detail = "Perch was not recording for about $minutes min before it started again."
        coroutineScope.launch { raise(
            event = AlertEvent(type = AlertType.SYSTEM, title = "Camera was offline for $minutes min", description = detail, timestamp = endedAt),
            snapshot = null,
            notificationId = ID_OFFLINE,
            alwaysNotify = true
        ) }
    }

    /** Deletes snapshot files older than [olderThanTimestamp] (their alerts are pruned too). */
    fun pruneSnapshots(olderThanTimestamp: Long) {
        snapshotDirectory(context).listFiles()
            ?.filter { it.isFile && it.lastModified() < olderThanTimestamp }
            ?.forEach { it.delete() }
    }

    fun release() = coroutineScope.cancel()

    private fun takeSnapshot(snapshot: () -> Snapshot?): Snapshot? = try {
        snapshot()
    } catch (e: Exception) {
        Log.w(tag, "Snapshot failed")
        null
    }

    private suspend fun raise(
        event: AlertEvent,
        snapshot: Snapshot?,
        notificationId: Int,
        alwaysNotify: Boolean = false,
        silent: Boolean = false
    ) {
        // Rotating the frame upright is the expensive part; it happens here, on IO.
        val jpeg = snapshot?.let { SnapshotEncoder.upright(it) }
        if (jpeg == null) {
            saver.save(event)
        } else {
            saver.save(event, SnapshotStore { snapshotDirectory(context) }, jpeg)
        }
        currentCoroutineContext().ensureActive()
        if (!silent) sendNotification(notificationId, event.title, event.description, jpeg, alwaysNotify)
    }

    private suspend fun sendNotification(
        notificationId: Int,
        title: String,
        message: String,
        jpeg: ByteArray?,
        alwaysNotify: Boolean
    ) {
        deliverNotification<NotificationCompat.Builder, android.app.Notification>(
            allowed = {
                (alwaysNotify || preferences.settingsFlow.value.pushNotificationsEnabled) &&
                    PermissionHelper.hasNotificationPermission(context) &&
                    context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
            },
            builder = { notificationBuilder(notificationId, title, message) },
            buildPicture = jpeg?.let { bytes ->
                { builder ->
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                        inSampleSize = 2
                    })?.let { picture ->
                        builder.setLargeIcon(picture)
                            .setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as Bitmap?))
                            .build()
                    }
                }
            },
            buildText = { builder, onlyAlertOnce ->
                if (onlyAlertOnce) builder.setOnlyAlertOnce(true)
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(message)).build()
            },
            post = { context.getSystemService(NotificationManager::class.java).notify(notificationId, it) }
        )
    }

    private fun notificationBuilder(notificationId: Int, title: String, message: String): NotificationCompat.Builder {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(context, PerchApp.CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_notification).setColor(PerchApp.COLOR)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
    }
}

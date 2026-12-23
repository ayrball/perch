package com.perch.cam.detection

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.core.app.NotificationCompat
import com.perch.cam.MainActivity
import com.perch.cam.PerchApp
import com.perch.cam.R
import com.perch.cam.data.AlertDao
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.PerchPreferences
import com.perch.cam.util.formatBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class AlertManager(
    private val context: Context,
    private val alertDao: AlertDao,
    private val preferences: PerchPreferences = PerchPreferences(context)
) {
    private val tag = "Perch:AlertManager"
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Cooldown maps to prevent notification spam
    private var lastMotionAlertTime = 0L
    private var lastFaceAlertTime = 0L
    private var lastStorageAlertTime = 0L
    private val alertCooldownMs = 30_000L // 30 seconds cooldown per type

    companion object {
        private const val STORAGE_ALERT_COOLDOWN_MS = 30 * 60_000L
        private const val ID_MOTION = 1001
        private const val ID_FACE = 1002
        private const val ID_STORAGE = 1003
        private const val ID_OFFLINE = 1004

        /** Where alert snapshot JPEGs live (app-private, never in the recordings folder). */
        fun snapshotDirectory(context: Context): File = File(context.filesDir, "snapshots")
    }

    /**
     * [snapshot] is only invoked when the alert actually fires (past the cooldown), on the caller's
     * thread, so it can read the camera frame while it is still open.
     */
    fun onMotionDetected(changedRatio: Float, snapshot: () -> Snapshot? = { null }) {
        val now = System.currentTimeMillis()
        if (now - lastMotionAlertTime < alertCooldownMs) return
        lastMotionAlertTime = now

        Log.d(tag, "Motion alert triggered: ratio=$changedRatio")
        raise(
            event = AlertEvent(
                type = AlertType.MOTION,
                title = "Motion Detected",
                description = "Significant movement detected in monitored area",
                timestamp = now,
                confidence = (changedRatio * 10).coerceAtMost(1.0f)
            ),
            snapshot = takeSnapshot(snapshot),
            notificationId = ID_MOTION,
            notificationTitle = "⚠️ Motion Detected",
            notificationText = "Perch detected movement in your camera zone.",
            silent = preferences.settingsFlow.value.alertsPeopleOnly
        )
    }

    fun onFaceDetected(faceCount: Int, snapshot: () -> Snapshot? = { null }) {
        val now = System.currentTimeMillis()
        if (now - lastFaceAlertTime < alertCooldownMs) return
        lastFaceAlertTime = now

        Log.d(tag, "Face alert triggered: count=$faceCount")

        val title = if (faceCount == 1) "Person Detected" else "$faceCount People Detected"
        val desc = if (faceCount == 1) "A person was spotted in frame" else "Multiple people detected in frame"
        raise(
            event = AlertEvent(
                type = AlertType.FACE_STRANGER,
                title = title,
                description = desc,
                timestamp = now,
                faceCount = faceCount,
                confidence = 0.95f
            ),
            snapshot = takeSnapshot(snapshot),
            notificationId = ID_FACE,
            notificationTitle = "👤 $title",
            notificationText = "Perch camera identified $desc."
        )
    }

    /** Recording is paused because there is not enough room for another segment. */
    fun onStorageFull(freeBytes: Long, requiredBytes: Long) {
        val now = System.currentTimeMillis()
        if (now - lastStorageAlertTime < STORAGE_ALERT_COOLDOWN_MS) return
        lastStorageAlertTime = now
        val detail = "Only ${formatBytes(freeBytes)} free, the next segment needs ${formatBytes(requiredBytes)}. " +
            "Recording resumes when space is freed."
        raise(
            event = AlertEvent(type = AlertType.SYSTEM, title = "Storage full", description = detail, timestamp = now),
            snapshot = null,
            notificationId = ID_STORAGE,
            notificationTitle = "Perch stopped recording: storage full",
            notificationText = detail,
            alwaysNotify = true
        )
    }

    /** The camera was not running for a while without being stopped (crash, kill, power loss). */
    fun onCameraWasOffline(downtimeMs: Long, endedAt: Long) {
        val minutes = (downtimeMs / 60_000L).coerceAtLeast(1)
        val detail = "Perch was not recording for about $minutes min before it started again."
        raise(
            event = AlertEvent(type = AlertType.SYSTEM, title = "Camera was offline for $minutes min", description = detail, timestamp = endedAt),
            snapshot = null,
            notificationId = ID_OFFLINE,
            notificationTitle = "Perch was offline for $minutes min",
            notificationText = detail,
            alwaysNotify = true
        )
    }

    /** Deletes snapshot files older than [olderThanTimestamp] (their alerts are pruned too). */
    fun pruneSnapshots(olderThanTimestamp: Long) {
        snapshotDirectory(context).listFiles()
            ?.filter { it.isFile && it.lastModified() < olderThanTimestamp }
            ?.forEach { it.delete() }
    }

    private fun takeSnapshot(snapshot: () -> Snapshot?): Snapshot? = try {
        snapshot()
    } catch (e: Exception) {
        Log.w(tag, "Snapshot failed", e)
        null
    }

    private fun raise(
        event: AlertEvent,
        snapshot: Snapshot?,
        notificationId: Int,
        notificationTitle: String,
        notificationText: String,
        alwaysNotify: Boolean = false,
        silent: Boolean = false
    ) {
        coroutineScope.launch {
            // Rotating the frame upright is the expensive part; it happens here, on IO.
            val jpeg = snapshot?.let { SnapshotEncoder.upright(it) }
            val path = jpeg?.let { saveSnapshot(it, event) }
            saveAlert(event.copy(snapshotPath = path))
            if (!silent) sendNotification(notificationId, notificationTitle, notificationText, jpeg, alwaysNotify)
        }
    }

    private fun saveSnapshot(jpeg: ByteArray, event: AlertEvent): String? = try {
        val dir = snapshotDirectory(context).apply { mkdirs() }
        File(dir, "alert_${event.timestamp}_${event.type.name.lowercase()}.jpg")
            .apply { writeBytes(jpeg) }
            .absolutePath
    } catch (e: Exception) {
        Log.w(tag, "Could not save snapshot", e)
        null
    }

    /** A full disk or locked database must never take the camera service down with it. */
    private suspend fun saveAlert(event: AlertEvent) {
        try {
            alertDao.insertAlert(event)
        } catch (e: Exception) {
            Log.e(tag, "Could not save alert", e)
        }
    }

    private fun sendNotification(
        notificationId: Int,
        title: String,
        message: String,
        jpeg: ByteArray?,
        alwaysNotify: Boolean
    ) {
        // Detection events are always recorded; the setting only controls the phone's own
        // heads-up alerts. Problems with the camera itself are always shown.
        if (!alwaysNotify && !preferences.settingsFlow.value.pushNotificationsEnabled) return

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(context, PerchApp.CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)

        val picture = jpeg?.let { decodeForNotification(it) }
        if (picture != null) {
            builder.setLargeIcon(picture)
                .setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as Bitmap?))
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(message))
        }

        notificationManager.notify(notificationId, builder.build())
    }

    private fun decodeForNotification(jpeg: ByteArray): Bitmap? = try {
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 2 })
    } catch (e: Exception) {
        null
    }
}

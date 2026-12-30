package com.perch.cam.viewer

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import com.perch.cam.MainActivity
import com.perch.cam.PerchApp
import com.perch.cam.R

internal object ViewerAlertPrivacy {
    const val ALERT_ID = 3002
    const val OFFLINE_ID = 3003
    private const val LOCK_KEY = "unlock"
    private const val MIGRATED_KEY = "locked_alerts_migrated"

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences("perch_viewer_options", Context.MODE_PRIVATE)

    fun locked(prefs: SharedPreferences): Boolean = prefs.getBoolean(LOCK_KEY, false)

    @Synchronized
    internal fun migrateLockedAlerts(prefs: SharedPreferences, clear: () -> Unit) {
        if (prefs.getBoolean(MIGRATED_KEY, false)) return
        if (locked(prefs)) clear()
        prefs.edit().putBoolean(MIGRATED_KEY, true).apply()
    }

    fun isViewerAlert(id: Int): Boolean = id == ALERT_ID || id == OFFLINE_ID

    // Active notifications omit snoozed items. Also cancel both known tags per camera.
    internal fun clearCamera(id: String, cancel: (String, Int) -> Unit) {
        cancel(id, ALERT_ID)
        cancel(id, OFFLINE_ID)
    }

    @Synchronized
    fun removed(context: Context, id: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        clearCamera(id, manager::cancel)
    }

    fun clearAlerts(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val ids = CameraStore.get(context).cameras.value.mapTo(mutableSetOf()) { it.id }
        manager.activeNotifications.filter { isViewerAlert(it.id) }.mapNotNullTo(ids) { it.tag }
        ids.forEach { clearCamera(it, manager::cancel) }
    }

    // A detailed post must finish before clearing, or see the new setting and omit details.
    @Synchronized
    fun setLock(prefs: SharedPreferences, enabled: Boolean, clear: () -> Unit) {
        prefs.edit().putBoolean(LOCK_KEY, enabled).apply()
        if (enabled) clear()
    }

    @Synchronized
    fun post(prefs: SharedPreferences, publish: (locked: Boolean) -> Unit) {
        publish(locked(prefs))
    }

    // Keep network work outside the monitor. The builder checks privacy again after the fetch.
    suspend fun fetchPicture(prefs: SharedPreferences, hasSnapshot: Boolean, fetch: suspend () -> Bitmap?): Bitmap? =
        if (hasSnapshot && !locked(prefs)) fetch() else null

    internal fun eventIntent(context: Context, event: CameraEvent) =
        Intent(context, MainActivity::class.java)
            .setAction("perch.event.${event.cameraId}")
            .putExtra(MainActivity.EXTRA_CAMERA_ID, event.cameraId)
            .putExtra(MainActivity.EXTRA_SHOW_DAY, event.kind == EventKind.MESSAGE)
            .putExtra(MainActivity.EXTRA_EVENT_TIMESTAMP, event.timestamp)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun eventNotification(
        context: Context, camera: String, event: CameraEvent, more: Int, whenMs: Long, picture: Bitmap?, locked: Boolean
    ): Notification {
        val open = eventIntent(context, event)
        val tap = PendingIntent.getActivity(
            context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (locked) "Open Perch to view details." else if (more > 0) "$camera, and $more more" else camera
        val builder = NotificationCompat.Builder(context, PerchApp.CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_notification).setColor(PerchApp.COLOR)
            .setContentTitle(if (locked) "New Perch alert" else event.title)
            .setContentText(text)
            .setWhen(whenMs)
            .setShowWhen(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            // The picture shows somebody's home, so a locked phone shows only that there is news.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(tap)
        if (!locked && picture != null) {
            builder.setLargeIcon(picture)
                .setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as Bitmap?))
        }
        return builder.build()
    }

    fun offlineNotification(context: Context, id: String, camera: String, locked: Boolean): Notification {
        val open = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_CAMERA_ID, id)
            .setAction("perch.offline.$id")
        val tap = PendingIntent.getActivity(context, 0, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(context, PerchApp.CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_notification).setColor(PerchApp.COLOR)
            .setOnlyAlertOnce(true)
            .setContentTitle(if (locked) "Camera offline" else "Cannot reach $camera")
            .setContentText(if (locked) "Open Perch to view details."
                else "No connection for 2 minutes. Check both phones and their networks.")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(tap).setAutoCancel(true).build()
    }
}

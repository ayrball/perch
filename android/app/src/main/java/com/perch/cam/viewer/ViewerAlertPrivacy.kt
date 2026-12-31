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
import com.perch.cam.data.KeystoreSecretCipher
import com.perch.cam.data.SecretCipher
import com.perch.cam.receiver.optionalNotification

internal object ViewerAlertPrivacy {
    const val ALERT_ID = 3002
    const val OFFLINE_ID = 3003
    private const val PENDING_KEY = "pending_removed_alert_tags"
    private const val UNSAVED_KEY = "unsaved_alert_count"
    // Only camera tags, never pairings. All production access holds the privacy monitor.
    private val unsaved = java.util.WeakHashMap<SharedPreferences, Set<String>>()
    private const val LOCK_KEY = "unlock"
    private const val MIGRATED_KEY = "locked_alerts_migrated"

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences("perch_viewer_options", Context.MODE_PRIVATE)

    fun locked(prefs: SharedPreferences): Boolean = prefs.getBoolean(LOCK_KEY, false)

    private fun attempt(action: () -> Boolean): Boolean {
        var complete = false
        optionalNotification { complete = action() }
        return complete
    }

    @Synchronized
    internal fun migrateLockedAlerts(prefs: SharedPreferences, clear: () -> Boolean) {
        if (prefs.getBoolean(MIGRATED_KEY, false)) return
        if (locked(prefs)) finishCleanup(prefs, clear)
    }

    private fun finishCleanup(prefs: SharedPreferences, clear: () -> Boolean): Boolean {
        if (!attempt(clear) || prefs.getInt(UNSAVED_KEY, 0) != 0 || prefs.contains(PENDING_KEY)) return false
        prefs.edit().putBoolean(MIGRATED_KEY, true).apply()
        return true
    }

    fun isViewerAlert(id: Int): Boolean = id == ALERT_ID || id == OFFLINE_ID

    // Active notifications omit snoozed items. Always try both IDs for each known camera.
    internal fun clearCamera(id: String, cancel: (String, Int) -> Unit): Boolean {
        fun cancelOne(number: Int) = attempt {
            cancel(id, number)
            true
        }
        val event = cancelOne(ALERT_ID)
        val offline = cancelOne(OFFLINE_ID)
        return event && offline
    }

    @Synchronized
    fun cleanupPending(prefs: SharedPreferences): Boolean =
        prefs.contains(PENDING_KEY) || prefs.getInt(UNSAVED_KEY, 0) != 0 ||
            (locked(prefs) && !prefs.getBoolean(MIGRATED_KEY, false))

    // After process death only the count survives. A later empty scan cannot prove cleanup.
    @Synchronized
    fun needsManualClear(prefs: SharedPreferences): Boolean =
        prefs.getInt(UNSAVED_KEY, 0) > unsaved[prefs].orEmpty().size

    @Synchronized
    fun confirmManualClear(prefs: SharedPreferences) {
        if (!needsManualClear(prefs)) return
        // Acknowledge only lost tags. Keep every recoverable retry and the migration pending.
        prefs.edit().putInt(UNSAVED_KEY, unsaved[prefs].orEmpty().size).apply()
    }

    // Keep unreadable entries for a later start. Never write a plaintext fallback.
    internal class PendingTags(private val prefs: SharedPreferences, private val cipher: SecretCipher) {
        private val unreadable = mutableSetOf<String>()
        private val encoded = mutableMapOf<String, String>()
        private val memory = unsaved[prefs].orEmpty()
        private val lost = needsManualClear(prefs)
        val ids: Set<String> get() = encoded.keys + memory

        init {
            for (stored in prefs.getStringSet(PENDING_KEY, emptySet()).orEmpty()) {
                val read = attempt {
                    val id = cipher.decrypt(stored)
                    if (id.isNotEmpty()) encoded[id] = stored
                    id.isNotEmpty()
                }
                if (!read) unreadable.add(stored)
            }
        }

        fun save(failed: Set<String>): Boolean {
            val keep = unreadable.toMutableSet()
            val retry = mutableSetOf<String>()
            for (id in failed) {
                val saved = attempt {
                    val existing = encoded[id]?.takeIf(cipher::isEncrypted)
                    val stored = existing ?: cipher.encrypt(id)
                    if (stored == id || !cipher.isEncrypted(stored)) return@attempt false
                    keep.add(stored)
                    true
                }
                if (!saved) retry.add(id)
            }
            val editor = prefs.edit()
            if (keep.isEmpty()) editor.remove(PENDING_KEY) else editor.putStringSet(PENDING_KEY, keep)
            val complete = unreadable.isEmpty() && retry.isEmpty() && !lost
            if (failed.isNotEmpty() || !complete) editor.remove(MIGRATED_KEY)
            if (retry.isEmpty()) unsaved.remove(prefs) else unsaved[prefs] = retry
            // One extra count keeps earlier lost tags pending even if new failures occur.
            val count = retry.size + if (lost) 1 else 0
            if (count != prefs.getInt(UNSAVED_KEY, 0)) {
                if (!editor.putInt(UNSAVED_KEY, count).commit()) return false
            } else editor.apply()
            return complete
        }
    }

    fun removeCamera(context: Context, id: String, remove: () -> Boolean): CameraStore.Removal =
        removeCamera(preferences(context), id, KeystoreSecretCipher(), remove) { tag, number ->
            context.getSystemService(NotificationManager::class.java).cancel(tag, number)
        }

    // Both post paths check membership under this monitor. Until both cancellations
    // finish, even an interruption leaves the camera in the store for another attempt.
    @Synchronized
    internal fun removeCamera(
        prefs: SharedPreferences, id: String, cipher: SecretCipher,
        remove: () -> Boolean, cancel: (String, Int) -> Unit
    ): CameraStore.Removal {
        val cleared = clearCamera(id, cancel)
        if (!cleared || prefs.contains(PENDING_KEY) || prefs.getInt(UNSAVED_KEY, 0) != 0) {
            val pending = PendingTags(prefs, cipher)
            pending.save(if (cleared) pending.ids - id else pending.ids + id)
        }
        if (!cleared) return CameraStore.Removal.ALERTS_PENDING
        return if (remove()) CameraStore.Removal.REMOVED else CameraStore.Removal.BLOCKED
    }

    fun clearAlerts(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return clearAlerts(
            known = { CameraStore.get(context).alertIds },
            active = { manager.activeNotifications.asSequence().map { it.tag to it.id } },
            pending = PendingTags(preferences(context), KeystoreSecretCipher()),
            cancel = manager::cancel
        )
    }

    internal fun clearAlerts(
        known: () -> AlertCameraIds,
        active: () -> Sequence<Pair<String?, Int>>,
        pending: PendingTags? = null,
        cancel: (String, Int) -> Unit
    ): Boolean {
        val ids = pending?.ids.orEmpty().toMutableSet()
        val available = attempt {
            val cameras = known()
            ids.addAll(cameras.ids)
            cameras.complete
        }
        val enumerated = attempt {
            for ((tag, number) in active()) {
                if (tag != null && isViewerAlert(number)) ids.add(tag)
            }
            true
        }
        val failed = ids.filterNotTo(mutableSetOf()) { clearCamera(it, cancel) }
        val saved = pending?.save(failed) ?: true
        return available && enumerated && failed.isEmpty() && saved
    }

    // A detailed post must finish before clearing, or see the new setting and omit details.
    @Synchronized
    fun setLock(prefs: SharedPreferences, enabled: Boolean, clear: () -> Boolean): Boolean {
        // Invalidate even a previous successful migration atomically with enrollment.
        prefs.edit().putBoolean(LOCK_KEY, enabled).remove(MIGRATED_KEY).apply()
        return !enabled || finishCleanup(prefs, clear)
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

package com.perch.cam

import android.app.Notification
import android.app.NotificationManager
import android.content.Context

// Backup can still run after this phone switches to viewer mode.
// Production uses untagged notifications. Tests share a unique tag per run.
internal enum class NotificationSlot(val id: Int) {
    BACKUP(3001),
    VIEWER_STATUS(3004),
    VIEWER_RECOVERY(3005);

    fun post(context: Context, notification: Notification, tag: String? = null) {
        context.getSystemService(NotificationManager::class.java).notify(tag, id, notification)
    }

    fun cancel(context: Context, tag: String? = null) {
        context.getSystemService(NotificationManager::class.java).cancel(tag, id)
    }
}

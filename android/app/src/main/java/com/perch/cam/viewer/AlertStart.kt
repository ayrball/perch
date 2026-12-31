package com.perch.cam.viewer

import com.perch.cam.data.PerchSettings
import com.perch.cam.data.PhoneRole
import com.perch.cam.data.ViewerAlerts

internal val PerchSettings.wantsViewerAlerts: Boolean
    get() = role == PhoneRole.VIEWER && viewerAlerts != ViewerAlerts.OFF

internal enum class AlertStart {
    IDLE, UNREADABLE, READY;

    companion object {
        fun decide(settings: PerchSettings, read: () -> CameraSnapshot): AlertStart {
            if (!settings.wantsViewerAlerts) return IDLE
            val snapshot = read()
            return when {
                snapshot.cameras.isNotEmpty() -> READY
                snapshot.alerts.complete -> IDLE
                else -> UNREADABLE
            }
        }
    }

    // A successful request only queues the service. Only foreground success clears the notice.
    fun request(start: () -> Boolean, warn: () -> Unit, clear: () -> Unit) {
        when (this) {
            IDLE -> ViewerNotifications.optional(clear)
            UNREADABLE -> ViewerNotifications.optional(warn)
            READY -> {
                var queued = false
                ViewerNotifications.optional { queued = start() }
                if (!queued) ViewerNotifications.optional(warn)
            }
        }
    }

    fun promote(foreground: () -> Unit, warn: () -> Unit, clear: () -> Unit, stop: () -> Unit): Boolean {
        if (this == READY) return ViewerNotifications.start(foreground, warn, stop, clear)
        try {
            ViewerNotifications.optional(if (this == IDLE) clear else warn)
        } finally {
            stop()
        }
        return false
    }
}

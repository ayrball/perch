package com.perch.cam.receiver

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.perch.cam.MainActivity
import com.perch.cam.NotificationSlot.VIEWER_RECOVERY
import com.perch.cam.PerchApp
import com.perch.cam.R
import kotlinx.coroutines.CancellationException

/** Only for optional notices. Foreground start and alert delivery must observe failures. */
internal fun optionalNotification(action: () -> Unit) {
    try {
        action()
    } catch (failure: Exception) {
        // Android can wrap cancellation or fatal errors. Stop at a repeated cause.
        val seen = java.util.IdentityHashMap<Throwable, Boolean>()
        var cause: Throwable? = failure
        while (cause != null && seen.put(cause, true) == null) {
            if (cause is CancellationException || cause is Error) throw cause
            cause = cause.cause
        }
    }
}

/**
 * The one-tap "resume monitoring" notification. Used whenever Android will not let Perch start
 * the camera on its own: after a reboot, after the system restarted a killed service, or when a
 * permission is missing. Opening the app from it starts recording again.
 */
object ResumeNotifier {
    private const val NOTIFICATION_ID = 1005

    enum class Reason(val title: String, val text: String) {
        BOOT("Perch is not recording", "The phone restarted. Tap to resume 24/7 monitoring."),
        UPDATED("Perch was updated", "Tap to resume monitoring with the new version."),
        RESTART_BLOCKED("Perch stopped recording", "Android stopped the camera in the background. Tap to resume."),
        PERMISSION("Perch needs the camera permission", "Tap to open Perch and allow camera access so it can record."),
        ALERTS_BLOCKED("Perch alerts are off", "Tap to open Perch and try again.")
    }

    private val Reason.id get() = if (this == Reason.ALERTS_BLOCKED) VIEWER_RECOVERY.id else NOTIFICATION_ID

    fun notify(context: Context, reason: Reason) = optionalNotification {
        val notification = build(context, reason)
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(reason.id, notification)
    }

    internal fun build(
        context: Context,
        reason: Reason,
        activity: (Int, Intent, Int) -> PendingIntent = { code, intent, flags ->
            requireNotNull(PendingIntent.getActivity(context, code, intent, flags))
        }
    ): Notification {
        val viewer = reason == Reason.ALERTS_BLOCKED
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (viewer) {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                action = MainActivity.ACTION_RETRY_ALERTS
            }
        }
        val pendingIntent = activity(
            reason.id, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(context, PerchApp.CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_notification).setColor(PerchApp.COLOR)
            .setContentTitle(reason.title)
            .setContentText(reason.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason.text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(reason != Reason.PERMISSION) // stays until monitoring actually resumes
            .setOnlyAlertOnce(viewer)
            .setAutoCancel(!viewer)
            .setContentIntent(pendingIntent)
            .build()
    }

    fun cancelViewer(context: Context) = optionalNotification {
        VIEWER_RECOVERY.cancel(context)
    }

    fun cancel(context: Context) = optionalNotification {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
    }
}

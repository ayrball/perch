package com.perch.cam.push

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.workDataOf
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.perch.cam.MainActivity
import com.perch.cam.PerchApp
import com.perch.cam.R
import java.util.concurrent.TimeUnit

class PushService : FirebaseMessagingService() {
    override fun onCreate() {
        super.onCreate()
        PushAlerts.initializeReceiver(this)
    }

    override fun onNewToken(token: String) {
        // Fetch the current token in the worker. Do not put credentials in WorkManager's database.
        if (PushAlerts.viewer(this)) PushRefresh.changed(this)
    }

    @SuppressLint("MissingPermission") // Check the app and channel before posting.
    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data["perch"] != "wake" || !PushAlerts.viewer(this)) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = PerchApp.CHANNEL_ALERTS_ID
        if (!manager.areNotificationsEnabled() ||
            manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return

        val store = PushAlerts.prefs(this)
        val now = System.currentTimeMillis()
        val latest = manager.activeNotifications.filter { it.notification.channelId == channel }
            .maxOfOrNull { it.postTime } ?: 0L
        if (!PushPolicy.show(message.data, now, store.getLong("received", 0L), latest)) return
        val tap = PendingIntent.getActivity(this, PushAlerts.NOTIFICATION,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification).setColor(PerchApp.COLOR)
            .setContentTitle("Perch alert")
            .setContentText("Open Perch to check your cameras.")
            .setContentIntent(tap).setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .build()
        if (!PushAlerts.viewer(this)) return
        try {
            manager.notify(PushAlerts.NOTIFICATION, notification)
            store.edit().putLong("received", now).apply()
        } catch (_: SecurityException) {
            // Notification access changed while constructing the alert.
        }
    }
}

class PushRefresh(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (PushAlerts.refresh(applicationContext) || runAttemptCount >= 4) Result.success() else Result.retry()

    companion object {
        private const val PERIODIC = "perch.push.renew"
        private const val IMMEDIATE = "perch.push.refresh"
        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context) {
            val work = PeriodicWorkRequestBuilder<PushRefresh>(1, TimeUnit.DAYS)
                .setInitialDelay(1, TimeUnit.DAYS).setConstraints(network).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, work)
        }

        fun changed(context: Context) {
            val work = OneTimeWorkRequestBuilder<PushRefresh>().setConstraints(network).build()
            WorkManager.getInstance(context).enqueueUniqueWork(IMMEDIATE, ExistingWorkPolicy.REPLACE, work)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).apply {
                cancelUniqueWork(PERIODIC)
                cancelUniqueWork(IMMEDIATE)
            }
        }
    }
}

class PushWakeRetry(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("consent") ?: return Result.success()
        val event = WakeEvent.restore(inputData.getString("eventId")) ?: return Result.success()
        val started = inputData.getLong("started", 0)
        return if (PushAlerts.retryWake(applicationContext, id, started, runAttemptCount, event)) Result.success()
            else Result.retry()
    }

    companion object {
        private const val NAME = "perch.push.wake"

        internal fun schedule(context: Context, id: String, started: Long, event: WakeEvent) {
            val request = OneTimeWorkRequestBuilder<PushWakeRetry>()
                .setInputData(workDataOf("consent" to id, "started" to started, "eventId" to event.eventId.toString()))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(10, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(NAME)
        }
    }
}

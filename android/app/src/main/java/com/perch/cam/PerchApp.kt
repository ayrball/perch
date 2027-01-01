package com.perch.cam

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.work.Configuration
import com.perch.cam.data.PerchDatabase
import com.perch.cam.data.PerchPreferences
import com.perch.cam.viewer.ViewerAlertPrivacy

class PerchApp : Application(), Configuration.Provider {

    companion object {
        const val CHANNEL_RECORDING_ID = "perch_recording_channel"
        const val CHANNEL_ALERTS_ID = "perch_alerts_channel"
        const val CHANNEL_WATCHING_ID = "perch_watching_channel"
        /** The green of the app, for its notifications. */
        const val COLOR = 0xFF0B6B4B.toInt()
        lateinit var instance: PerchApp
            private set
    }

    val database: PerchDatabase by lazy {
        PerchPreferences(this) // first: it recognises an old install by the database that is already there
        PerchDatabase.getDatabase(this)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Clean interrupted voice drafts off the main thread.
        kotlin.concurrent.thread(name = "perch-draft-cleanup", isDaemon = true) {
            com.perch.cam.voice.VisitorFiles.prepareCache(this)
        }
        createNotificationChannels()
        ViewerAlertPrivacy.migrateLockedAlerts(ViewerAlertPrivacy.preferences(this)) {
            ViewerAlertPrivacy.clearAlerts(this)
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(android.util.Log.INFO)
            .build()

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            // Foreground Service Channel (Low importance so it doesn't chime constantly)
            val recordingChannel = NotificationChannel(
                CHANNEL_RECORDING_ID,
                getString(R.string.channel_recording_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_recording_desc)
                setShowBadge(false)
            }

            // Security Alerts Channel (High importance: sound + heads-up notification)
            val alertsChannel = NotificationChannel(
                CHANNEL_ALERTS_ID,
                getString(R.string.channel_alerts_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.channel_alerts_desc)
                enableVibration(true)
                setShowBadge(true)
            }

            notificationManager.createNotificationChannel(recordingChannel)
            notificationManager.createNotificationChannel(alertsChannel)

            // On the viewer phone, while it waits for alerts. Android asks for a visible notification.
            val watchingChannel = NotificationChannel(
                CHANNEL_WATCHING_ID,
                getString(R.string.channel_watching_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = getString(R.string.channel_watching_desc)
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(watchingChannel)
        }
    }
}

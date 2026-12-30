package com.perch.cam.backup

import android.content.Context
import android.content.Intent
import com.perch.cam.data.PerchPreferences

/**
 * Connects and disconnects a Google account for Drive backup. A connection is only recorded
 * after a real authenticated Drive call succeeded, so the Settings screen never claims a
 * connection that does not work.
 */
internal class DriveConnector(context: Context) {
    companion object {
        private val attempts = DriveAttempts<Intent>()
    }

    val active = attempts.active

    fun pick() = attempts.beginPicker { DriveApiHelper.credential(appContext).newChooseAccountIntent() }

    fun launchIfNeeded(id: String, open: (Intent) -> Unit, failed: (String) -> Unit) =
        attempts.launchIfNeeded(id, open, failed)

    fun reauthorize(name: String): String? = synchronized(attempts) {
        val settings = preferences.settingsFlow.value
        if (!settings.googleDriveConnected || name.isBlank() || settings.googleDriveAccount != name) return null
        attempts.begin(name)
    }

    fun result(id: String, approved: Boolean, picked: String?, denied: () -> Unit) =
        attempts.result(id, approved, picked, denied)

    private val appContext = context.applicationContext
    private val preferences = PerchPreferences(appContext)
    private val status = BackupStatusStore.get(appContext)

    suspend fun connect(id: String, consent: (String) -> Unit, error: (String) -> Unit) {
        attempts.verify(id, check = { name ->
            val helper = DriveApiHelper(appContext)
            helper.initializeWithAccount(name)
            helper.verifyAccess()
        }) { accountName, result ->
            when (result) {
                is DriveResult.Success -> {
                    preferences.updateSettings { it.copy(googleDriveConnected = true, googleDriveAccount = accountName) }
                    status.recordHealthy()
                    status.recordQuota(result.value.quota)
                    BackupNotifier.cancel(appContext)
                    val scheduler = BackupScheduler(appContext)
                    scheduler.schedulePeriodicBackup()
                    scheduler.scheduleImmediateBackup()
                }
                is DriveResult.AuthRequired -> {
                    val intent = result.consentIntent
                    if (intent == null) error("Google rejected the sign-in. Check the OAuth setup in docs/GOOGLE_DRIVE_SETUP.md.")
                    else consent(attempts.begin(accountName, intent))
                }
                is DriveResult.QuotaExceeded -> error("This Google account has no storage left.")
                is DriveResult.Failed -> error(result.message)
            }
        }
    }

    fun disconnect() = attempts.disconnect {
        preferences.updateSettings { it.copy(googleDriveConnected = false, googleDriveAccount = "") }
        BackupScheduler(appContext).cancelAllBackups()
        // Wait for any sign-in notification under the status lock before cancelling it.
        status.clear()
        BackupNotifier.cancel(appContext)
    }
}

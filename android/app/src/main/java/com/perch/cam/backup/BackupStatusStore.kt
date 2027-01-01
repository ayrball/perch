package com.perch.cam.backup

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the UI and the control API show about cloud backup. Never contains secrets. */
data class BackupStatus(
    val needsAuth: Boolean = false,
    val driveFull: Boolean = false,
    val quotaUsedBytes: Long? = null,
    val quotaTotalBytes: Long? = null,
    val lastSyncMillis: Long = 0L,
    val lastError: String? = null
)

/**
 * Persists the outcome of the last backup run so Settings and the web viewer can show real
 * quota and sign-in state instead of placeholders.
 */
class BackupStatusStore internal constructor(private val prefs: SharedPreferences) {

    private constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("perch_backup_status", Context.MODE_PRIVATE)
    )

    internal val sessions = DriveSessions(this)
    private val _status = MutableStateFlow(load())
    val status: StateFlow<BackupStatus> = _status.asStateFlow()

    companion object {
        private const val FAILURE = "Backup failed"
        private const val CLEANUP_FAILURE = "Drive cleanup could not finish."

        @Volatile
        private var instance: BackupStatusStore? = null

        fun get(context: Context): BackupStatusStore =
            instance ?: synchronized(this) {
                instance ?: BackupStatusStore(context).also { instance = it }
            }
    }

    private fun load() = BackupStatus(
        needsAuth = prefs.getBoolean("needs_auth", false),
        driveFull = prefs.getBoolean("drive_full", false),
        quotaUsedBytes = prefs.takeIf { it.contains("quota_used") }?.getLong("quota_used", 0L),
        quotaTotalBytes = prefs.takeIf { it.contains("quota_total") }?.getLong("quota_total", 0L),
        lastSyncMillis = prefs.getLong("last_sync", 0L),
        lastError = loadError()
    )

    private fun safeError(error: String?) = when (error) {
        null, CLEANUP_FAILURE -> error
        else -> FAILURE
    }

    private fun loadError(): String? {
        val stored = prefs.getString("last_error", null) ?: return null
        val safe = safeError(stored)
        if (stored != safe) {
            // Replace the detail in memory before exposing the store. An empty commit waits
            // for pending writes and flushes current preferences without replaying old values.
            prefs.edit().putString("last_error", safe).apply()
            CoroutineScope(Dispatchers.IO).launch {
                var retryMillis = 250L
                while (!prefs.edit().commit()) {
                    delay(retryMillis)
                    retryMillis = (retryMillis * 2).coerceAtMost(300_000L)
                }
            }
        }
        return safe
    }

    @Synchronized
    fun update(change: (BackupStatus) -> BackupStatus) {
        val changed = change(_status.value)
        val next = changed.copy(lastError = safeError(changed.lastError))
        prefs.edit().apply {
            putBoolean("needs_auth", next.needsAuth)
            putBoolean("drive_full", next.driveFull)
            if (next.quotaUsedBytes != null) putLong("quota_used", next.quotaUsedBytes) else remove("quota_used")
            if (next.quotaTotalBytes != null) putLong("quota_total", next.quotaTotalBytes) else remove("quota_total")
            putLong("last_sync", next.lastSyncMillis)
            putString("last_error", next.lastError)
        }.apply()
        _status.value = next
    }

    fun recordQuota(quota: DriveQuota?) = update {
        it.copy(quotaUsedBytes = quota?.usedBytes, quotaTotalBytes = quota?.totalBytes)
    }

    /** Called after a successful Drive round trip: clears every error flag. */
    fun recordHealthy() = update {
        it.copy(needsAuth = false, driveFull = false, lastError = null, lastSyncMillis = System.currentTimeMillis())
    }

    fun recordNeedsAuth() = update { it.copy(needsAuth = true, lastError = FAILURE) }

    fun recordDriveFull() = update { it.copy(driveFull = true, lastError = FAILURE) }

    fun recordError() = update { it.copy(lastError = FAILURE) }

    fun recordCleanup(success: Boolean) = update {
        when {
            success && it.lastError == CLEANUP_FAILURE -> it.copy(lastError = null)
            !success && it.lastError == null -> it.copy(lastError = CLEANUP_FAILURE)
            else -> it
        }
    }

    /** Forget everything when the user disconnects the account. */
    fun clear() = update { BackupStatus() }
}

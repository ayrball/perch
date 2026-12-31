package com.perch.cam.backup

import androidx.work.ListenableWorker.Result
import com.perch.cam.data.PerchSettings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object BackupRunPolicy {
    fun enabled(settings: PerchSettings): Boolean =
        settings.autoUpload && settings.googleDriveConnected && settings.googleDriveAccount.isNotBlank()

    fun matches(start: PerchSettings, latest: PerchSettings): Boolean =
        enabled(latest) &&
            latest.googleDriveAccount == start.googleDriveAccount &&
            latest.cameraId == start.cameraId && latest.cameraName == start.cameraName &&
            latest.driveKeepDays == start.driveKeepDays && latest.driveMaxGb == start.driveMaxGb

    // A capability describes only the network Android queried.
    fun <T : Any> stableUnmetered(before: T, unmetered: Boolean, after: T?): Boolean? =
        if (before == after) unmetered else null

    // The queued job's constraint can be older than the owner's network preference.
    fun allows(start: PerchSettings, latest: PerchSettings, unmetered: Boolean?): Boolean =
        matches(start, latest) && (!latest.wifiOnly || unmetered == true)
}

// Owned by the process-wide status store. Connector takes attempts -> store -> preferences.
// Guard callbacks may hold the guard or storage lock, so they only read the volatile generation.
internal class DriveSessions(private val statusLock: Any) {
    @Volatile private var generation = 0L

    fun replace(reset: () -> Unit) = synchronized(statusLock) {
        generation++
        reset()
    }

    fun start(latest: () -> PerchSettings, unmetered: () -> Boolean?): BackupRunGuard =
        synchronized(statusLock) {
            val captured = generation
            BackupRunGuard(latest(), latest, { generation == captured }, unmetered)
        }
}

// One guard covers the queue, transfer callbacks, cleanup and database recovery.
internal class BackupRunGuard(
    val start: PerchSettings,
    private val latest: () -> PerchSettings,
    private val sameSession: () -> Boolean = { true },
    private val unmetered: () -> Boolean?
) {
    private var interrupted = false
    private var unknownNetwork = false
    private var retryEligible = start.wifiOnly && BackupRunPolicy.enabled(start)

    private fun observe(): PerchSettings {
        val settings = latest()
        if (!sameSession() || !BackupRunPolicy.matches(start, settings)) {
            interrupted = true
            retryEligible = false
        }
        if (!settings.wifiOnly) retryEligible = false
        return settings
    }

    // Row claims hold the storage lock. Never query Android here.
    @Synchronized
    fun canClaim(): Boolean {
        observe()
        return !interrupted
    }

    @Synchronized
    fun current(): Boolean {
        val before = observe()
        if (interrupted) return false
        val network = if (before.wifiOnly) unmetered() else null
        val after = observe()
        if (!BackupRunPolicy.allows(start, after, network)) {
            unknownNetwork = !interrupted && before.wifiOnly && after.wifiOnly && network == null
            interrupted = true
        }
        return !interrupted
    }

    suspend fun finish(result: Result, runAttemptCount: Int): Result {
        val context = currentCoroutineContext()
        context.ensureActive()
        val retry = synchronized(this) {
            if (unknownNetwork) observe()
            unknownNetwork && retryEligible
        }
        context.ensureActive()
        if (!sameSession()) return Result.success()
        return if (retry) boundedBackupRetry(runAttemptCount) else result
    }
}

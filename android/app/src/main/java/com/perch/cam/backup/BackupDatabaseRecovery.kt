package com.perch.cam.backup

import android.database.sqlite.SQLiteException
import androidx.work.ListenableWorker.Result
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val MAX_ATTEMPTS = 8

internal fun boundedBackupRetry(runAttemptCount: Int): Result =
    if (runAttemptCount >= MAX_ATTEMPTS) Result.success() else Result.retry()

// Only WorkManager can restart the pass. A previous deletion may already have succeeded.
internal suspend fun withBackupDatabaseRecovery(
    runAttemptCount: Int,
    current: () -> Boolean,
    status: () -> BackupStatusStore,
    run: suspend () -> Result
): Result = try {
    run()
} catch (_: SQLiteException) {
    val context = currentCoroutineContext()
    context.ensureActive()
    val canReport = current()
    context.ensureActive()
    if (!canReport) Result.success() else {
        val store = status()
        // Serialize the last account check and the warning with clear() on disconnect.
        synchronized(store) {
            context.ensureActive()
            val canWrite = current()
            context.ensureActive()
            if (canWrite) store.recordCleanup(success = false)
        }
        context.ensureActive()
        val canRetry = current()
        context.ensureActive()
        if (canRetry) boundedBackupRetry(runAttemptCount) else Result.success()
    }
}

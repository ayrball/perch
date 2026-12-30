package com.perch.cam.backup

import androidx.work.ListenableWorker.Result
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun stopForDriveAuth(
    current: () -> Boolean,
    statusLock: Any,
    recordNeedsAuth: () -> Unit,
    notify: () -> Unit
): Result {
    val context = currentCoroutineContext()
    fun active(): Boolean {
        context.ensureActive()
        val valid = current()
        context.ensureActive()
        return valid
    }

    // Disconnect clears the store under this same lock.
    synchronized(statusLock) {
        if (!active()) return Result.success()
        recordNeedsAuth()
        if (active()) notify()
    }
    return Result.success()
}

internal class DriveCleanup(
    private val days: Int,
    private val gb: Int,
    private val current: () -> Boolean,
    private val fetchQuota: suspend () -> DriveResult<DriveQuota?>,
    private val recordQuota: (DriveQuota?) -> Unit,
    private val list: suspend () -> DriveResult<List<DriveClip>>,
    private val retire: suspend (String) -> Unit,
    private val delete: suspend (DriveClip) -> DriveResult<Unit>
) {
    private sealed interface Outcome {
        object Done : Outcome
        object Failed : Outcome
        class SignIn(val auth: DriveResult.AuthRequired) : Outcome
    }

    suspend fun uploadWithQuotaRecovery(send: suspend () -> DriveResult<String>): DriveResult<String> {
        if (!current()) return DriveResult.Failed("Backup interrupted")
        val first = send()
        if (first !is DriveResult.QuotaExceeded || first.payloadBytes == null) return first
        return when (val outcome = clean(first.payloadBytes)) {
            is Outcome.SignIn -> outcome.auth
            Outcome.Failed -> first
            Outcome.Done -> {
                currentCoroutineContext().ensureActive()
                if (!current()) return first
                currentCoroutineContext().ensureActive()
                send()
            }
        }
    }

    suspend fun finish(
        uploadFailed: Boolean,
        runAttemptCount: Int,
        recordCleanup: (Boolean) -> Unit,
        needsAuth: suspend () -> Result
    ): Result {
        if (!current()) return Result.success()
        val outcome = if (uploadFailed) Outcome.Failed else clean()
        if (outcome is Outcome.SignIn) return needsAuth()
        if (!current()) return Result.success()
        recordCleanup(outcome == Outcome.Done)
        if (!current()) return Result.success()
        val quota = fetchQuota()
        currentCoroutineContext().ensureActive()
        if (!current()) return Result.success()
        when (quota) {
            is DriveResult.AuthRequired -> return needsAuth()
            is DriveResult.Success -> recordQuota(quota.value)
            else -> Unit // The final storage refresh is best effort.
        }
        return if (outcome == Outcome.Failed) boundedBackupRetry(runAttemptCount) else Result.success()
    }

    /** In quota mode only delete a sufficient subset of clips already due under the limits. */
    private suspend fun clean(payload: Long? = null): Outcome {
        currentCoroutineContext().ensureActive()
        if (!current()) return Outcome.Failed
        val noDeletion = if (payload == null) Outcome.Done else Outcome.Failed
        val quota = if (payload == null) null else {
            val result = fetchQuota()
            currentCoroutineContext().ensureActive()
            if (!current()) return Outcome.Failed
            if (result is DriveResult.AuthRequired) return Outcome.SignIn(result)
            val value = (result as? DriveResult.Success)?.value
            recordQuota(value)
            value ?: return Outcome.Failed
        }
        if (days == 0 && gb == 0) return noDeletion
        if (!current()) return Outcome.Failed
        val clips = when (val result = list()) {
            is DriveResult.AuthRequired -> return Outcome.SignIn(result)
            is DriveResult.Success -> result.value
            else -> return Outcome.Failed
        }
        val now = System.currentTimeMillis()
        val doomed = if (payload != null && quota != null) {
            DriveJanitor.quotaPlan(clips, now, days, gb, payload, quota.usedBytes, quota.totalBytes ?: return Outcome.Failed)
        } else DriveJanitor.plan(clips, now, days, gb)
        if (doomed.isEmpty()) return noDeletion

        val completed = retireThenDelete(
            clips = doomed,
            current = current,
            retire = { retire(it) },
            delete = {
                when (val result = delete(it)) {
                    is DriveResult.AuthRequired -> return Outcome.SignIn(result)
                    is DriveResult.Success -> true
                    else -> false
                }
            }
        )
        return if (completed) Outcome.Done else Outcome.Failed
    }
}

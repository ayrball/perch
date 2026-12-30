package com.perch.cam.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.perch.cam.PerchApp
import com.perch.cam.camera.SegmentedRecorder
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.UploadStatus
import com.perch.cam.storage.RetentionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.io.File as JavaFile

class DriveUploadWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    private val tag = "Perch:DriveUploadWorker"

    companion object {
        // The immediate and the periodic worker have different unique names, so serialize them
        // here instead of letting two runs upload the same file twice.
        private val runLock = Mutex()
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        runLock.withLock { upload() }
    }

    private suspend fun upload(): Result {
        val prefs = PerchPreferences(applicationContext)
        val settings = prefs.settingsFlow.value

        // A brief interruption must also stop the quota retry and the rest of this run.
        val interrupted = AtomicBoolean(false)
        fun current(): Boolean {
            if (interrupted.get()) return false
            // Read settings again after Android returns in case the account changed.
            val unmetered = if (prefs.settingsFlow.value.wifiOnly) activeNetworkUnmetered() else null
            if (!BackupRunPolicy.allows(settings, prefs.settingsFlow.value, unmetered)) interrupted.set(true)
            return !interrupted.get()
        }

        fun canClaim(): Boolean {
            if (!BackupRunPolicy.matches(settings, prefs.settingsFlow.value)) interrupted.set(true)
            return !interrupted.get()
        }

        return withBackupDatabaseRecovery(
            runAttemptCount, ::current,
            status = { BackupStatusStore.get(applicationContext) }
        ) {
            uploadQueue(prefs, settings, ::current, ::canClaim)
        }
    }

    private suspend fun uploadQueue(
        prefs: PerchPreferences,
        settings: PerchSettings,
        current: () -> Boolean,
        canClaim: () -> Boolean
    ): Result {
        val recordingDao = PerchApp.instance.database.recordingDao()
        // A previous run may have drained every queued clip while this job waited for runLock.
        if (shouldSkipImmediateBackup(tags, runAttemptCount, recordingDao::countByStatus)) {
            return Result.success()
        }

        val status = BackupStatusStore.get(applicationContext)
        if (!current()) return Result.success()

        // A kill mid-upload leaves rows in UPLOADING forever; nothing else is uploading now.
        RetentionManager.withUploadLock { recordingDao.resetStuckUploads() }

        if (!current()) return Result.success()
        val drive = DriveApiHelper(applicationContext)
        drive.initializeWithAccount(settings.googleDriveAccount)

        val retention = RetentionManager(recordingDao, prefs, SegmentedRecorder.recordingDirectory(applicationContext))
        val pending = recordingDao.getRecordingsByStatus(UploadStatus.PENDING)
        Log.d(tag, "Found ${pending.size} pending recordings to upload")

        var uploadFailed = false

        for (item in pending) {
            if (!current()) return Result.success()
            val file = JavaFile(item.filePath)
            suspend fun send() = drive.uploadVideoFile(file, settings.cameraId, settings.cameraName,
                item.fileSizeBytes, settings.driveMaxGb, current = current)
            val result = runUploadAttempt(
                recordingDao, item,
                // The row claim holds the storage lock. Check the network outside it in send.
                current = canClaim,
                send = {
                    if (!current()) return@runUploadAttempt DriveResult.Failed("Backup interrupted")
                    val first = send()
                    if (first is DriveResult.QuotaExceeded && first.payloadBytes != null &&
                        current() && clean(drive, settings, current, first.payloadBytes) && current()
                    ) {
                        currentCoroutineContext().ensureActive()
                        send()
                    } else first
                },
                acknowledge = { drive.acknowledge(file) }
            )
            if (!current()) return Result.success()
            when (result) {
                null -> continue
                is DriveResult.Success -> {
                    status.recordHealthy()
                    if (!current()) return Result.success()
                    BackupNotifier.cancel(applicationContext)
                    if (!current()) return Result.success()
                    retention.enforce()
                }
                is DriveResult.AuthRequired -> {
                    // Retrying cannot succeed until the user signs in, so stop instead of looping.
                    status.recordNeedsAuth()
                    if (!current()) return Result.success()
                    BackupNotifier.notifySignInRequired(applicationContext)
                    return Result.success()
                }
                is DriveResult.QuotaExceeded -> {
                    status.recordDriveFull()
                    if (!current()) return Result.success()
                    BackupNotifier.notifyDriveFull(applicationContext)
                    return Result.success()
                }
                is DriveResult.Failed -> {
                    status.recordError()
                    uploadFailed = true
                }
            }
        }

        if (!current()) return Result.success()
        val failed = uploadFailed || !clean(drive, settings, current)
        if (!current()) return Result.success()
        if (uploadFailed) status.recordError() else status.recordCleanup(success = !failed)
        if (!current()) return Result.success()
        val quota = drive.fetchQuota()
        if (!current()) return Result.success()
        if (quota is DriveResult.Success) status.recordQuota(quota.value)

        return if (failed) boundedBackupRetry(runAttemptCount) else Result.success()
    }

    private fun activeNetworkUnmetered(): Boolean? {
        return try {
            val manager = applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = manager.activeNetwork ?: return null
            val caps = manager.getNetworkCapabilities(network) ?: return null
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) && manager.activeNetwork == network
        } catch (_: RuntimeException) {
            null
        }
    }

    /** In quota mode only delete a sufficient subset of clips already due under the limits. */
    private suspend fun clean(
        drive: DriveApiHelper,
        settings: PerchSettings,
        current: () -> Boolean,
        payload: Long? = null
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (!current()) return false
        val days = settings.driveKeepDays
        val gb = settings.driveMaxGb
        val quota = if (payload == null) null else {
            val value = (drive.fetchQuota() as? DriveResult.Success)?.value
            if (!current()) return false
            BackupStatusStore.get(applicationContext).recordQuota(value)
            value ?: return false
        }
        if (days == 0 && gb == 0) return payload == null
        if (!current()) return false
        val clips = (drive.listClips(current = current) as? DriveResult.Success)?.value ?: return false
        val now = System.currentTimeMillis()
        val doomed = if (payload != null && quota != null) {
            DriveJanitor.quotaPlan(clips, now, days, gb, payload, quota.usedBytes, quota.totalBytes ?: return false)
        } else DriveJanitor.plan(clips, now, days, gb)
        if (doomed.isEmpty()) return payload == null

        // Absence from a folder listing cannot prove a file was deleted (moves, account changes).
        val dao = PerchApp.instance.database.recordingDao()
        return retireThenDelete(
            clips = doomed,
            current = current,
            retire = { RetentionManager.retireDriveCopy(dao, it) },
            delete = { drive.deleteClip(it, current = current) is DriveResult.Success }
        )
    }
}

internal suspend fun retireThenDelete(
    clips: List<DriveClip>,
    current: () -> Boolean,
    retire: suspend (String) -> Unit,
    delete: suspend (DriveClip) -> Boolean
): Boolean {
    for (clip in clips) {
        currentCoroutineContext().ensureActive()
        if (!current()) return false
        retire(clip.id)
        currentCoroutineContext().ensureActive()
        if (!current()) return false
        if (!delete(clip)) return false
    }
    return true
}

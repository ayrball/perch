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

        val cleanup = DriveCleanup(
            settings.driveKeepDays, settings.driveMaxGb, current,
            fetchQuota = drive::fetchQuota,
            recordQuota = status::recordQuota,
            list = { drive.listClips(current = current) },
            retire = { RetentionManager.retireDriveCopy(recordingDao, it) },
            delete = { drive.deleteClip(it, current = current) }
        )
        suspend fun needsAuth() = stopForDriveAuth(
            current, status, status::recordNeedsAuth,
            notify = { BackupNotifier.notifySignInRequired(applicationContext) }
        )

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
                send = { cleanup.uploadWithQuotaRecovery(::send) },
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
                is DriveResult.AuthRequired -> return needsAuth()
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

        return cleanup.finish(
            uploadFailed, runAttemptCount,
            recordCleanup = { if (uploadFailed) status.recordError() else status.recordCleanup(it) },
            needsAuth = ::needsAuth
        )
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
}

internal suspend inline fun retireThenDelete(
    clips: List<DriveClip>,
    current: () -> Boolean,
    retire: (String) -> Unit,
    delete: (DriveClip) -> Boolean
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

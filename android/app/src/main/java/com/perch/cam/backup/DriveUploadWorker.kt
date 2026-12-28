package com.perch.cam.backup

import android.content.Context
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File as JavaFile

class DriveUploadWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    private val tag = "Perch:DriveUploadWorker"

    companion object {
        private const val MAX_ATTEMPTS = 8

        // The immediate and the periodic worker have different unique names, so serialize them
        // here instead of letting two runs upload the same file twice.
        private val runLock = Mutex()
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        runLock.withLock { upload() }
    }

    private suspend fun upload(): Result {
        val recordingDao = PerchApp.instance.database.recordingDao()
        val prefs = PerchPreferences(applicationContext)
        val settings = prefs.settingsFlow.value
        val status = BackupStatusStore.get(applicationContext)

        if (!settings.autoUpload || !settings.googleDriveConnected || settings.googleDriveAccount.isBlank()) {
            Log.d(tag, "Cloud backup is off or no account is connected; skipping")
            return Result.success()
        }

        // A kill mid-upload leaves rows in UPLOADING forever; nothing else is uploading now.
        recordingDao.resetStuckUploads()

        val drive = DriveApiHelper(applicationContext)
        drive.initializeWithAccount(settings.googleDriveAccount)

        val retention = RetentionManager(recordingDao, prefs, SegmentedRecorder.recordingDirectory(applicationContext))
        val pending = recordingDao.getRecordingsByStatus(UploadStatus.PENDING)
        Log.d(tag, "Found ${pending.size} pending recordings to upload")

        fun current(): Boolean {
            val latest = prefs.settingsFlow.value
            return latest.autoUpload && latest.googleDriveConnected &&
                latest.googleDriveAccount == settings.googleDriveAccount &&
                latest.driveKeepDays == settings.driveKeepDays && latest.driveMaxGb == settings.driveMaxGb
        }

        var failure: String? = null

        for (item in pending) {
            if (!current()) return Result.success()
            val file = JavaFile(item.filePath)
            if (!item.localAvailable || !file.exists()) {
                Log.w(tag, "Local file gone for ${item.fileName}; marking failed")
                recordingDao.updateUploadStatus(item.id, UploadStatus.FAILED, null)
                continue
            }

            recordingDao.updateUploadStatus(item.id, UploadStatus.UPLOADING, null)
            suspend fun send() = drive.uploadVideoFile(file, settings.cameraId, settings.cameraName,
                item.fileSizeBytes, settings.driveMaxGb)
            val outcome = try {
                val first = send()
                if (first is DriveResult.QuotaExceeded && first.payloadBytes != null &&
                    clean(drive, settings, ::current, first.payloadBytes) && current()) send() else first
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    recordingDao.updateUploadStatus(item.id, UploadStatus.PENDING, null)
                }
                throw e
            }
            when (val result = outcome) {
                is DriveResult.Success -> {
                    // The file is already in Drive: record that even if WorkManager cancels this
                    // run right now, otherwise the same file would be uploaded again.
                    withContext(NonCancellable) {
                        recordingDao.updateUploadStatus(item.id, UploadStatus.UPLOADED, result.value)
                        drive.acknowledge(file)
                    }
                    if (!current()) return Result.success()
                    status.recordHealthy()
                    BackupNotifier.cancel(applicationContext)
                    retention.enforce()
                }
                is DriveResult.AuthRequired -> {
                    // Retrying cannot succeed until the user signs in, so stop instead of looping.
                    recordingDao.updateUploadStatus(item.id, UploadStatus.PENDING, null)
                    status.recordNeedsAuth()
                    BackupNotifier.notifySignInRequired(applicationContext)
                    return Result.success()
                }
                is DriveResult.QuotaExceeded -> {
                    recordingDao.updateUploadStatus(item.id, UploadStatus.PENDING, null)
                    status.recordDriveFull()
                    BackupNotifier.notifyDriveFull(applicationContext)
                    return Result.success()
                }
                is DriveResult.Failed -> {
                    recordingDao.updateUploadStatus(item.id, UploadStatus.PENDING, null)
                    status.recordError(result.message)
                    failure = result.message
                }
            }
        }

        if (!current()) return Result.success()
        if (failure == null) {
            if (!clean(drive, settings, ::current)) failure = "Drive cleanup could not finish."
        }
        failure?.let { status.recordError(it) }
        (drive.fetchQuota() as? DriveResult.Success)?.let { status.recordQuota(it.value) }

        return when {
            failure == null -> Result.success()
            runAttemptCount >= MAX_ATTEMPTS -> Result.success() // the periodic job tries again later
            else -> Result.retry()
        }
    }

    /** In quota mode only delete a sufficient subset of clips already due under the limits. */
    private suspend fun clean(
        drive: DriveApiHelper,
        settings: PerchSettings,
        current: () -> Boolean,
        payload: Long? = null
    ): Boolean {
        val days = settings.driveKeepDays
        val gb = settings.driveMaxGb
        val quota = if (payload == null) null else {
            val value = (drive.fetchQuota() as? DriveResult.Success)?.value
            BackupStatusStore.get(applicationContext).recordQuota(value)
            value ?: return false
        }
        if (days == 0 && gb == 0) return payload == null
        val clips = (drive.listClips() as? DriveResult.Success)?.value ?: return false
        val now = System.currentTimeMillis()
        val doomed = if (payload != null && quota != null) {
            DriveJanitor.quotaPlan(clips, now, days, gb, payload, quota.usedBytes, quota.totalBytes ?: return false)
        } else DriveJanitor.plan(clips, now, days, gb)
        if (doomed.isEmpty()) return payload == null

        // Absence from a folder listing cannot prove a file was deleted (moves, account changes).
        val dao = PerchApp.instance.database.recordingDao()
        for (clip in doomed) {
            if (!current()) return false
            RetentionManager.retireDriveCopy(dao, clip.id)
            if (!current() || drive.deleteClip(clip) !is DriveResult.Success) return false
        }
        return true
    }
}

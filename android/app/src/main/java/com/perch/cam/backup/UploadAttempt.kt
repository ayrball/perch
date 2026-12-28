package com.perch.cam.backup

import android.util.Log
import com.perch.cam.data.RecordingDao
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import com.perch.cam.storage.RetentionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/** A null result means the worker should skip this snapshot or its settings changed. */
internal suspend fun runUploadAttempt(
    dao: RecordingDao,
    item: RecordingItem,
    current: () -> Boolean,
    send: suspend () -> DriveResult<String>,
    acknowledge: () -> Unit
): DriveResult<String>? {
    val caller = currentCoroutineContext()
    caller.ensureActive()
    var claimed = false
    val outcome = try {
        RetentionManager.withUploadLock {
            val row = dao.getRecordingById(item.id) ?: return@withUploadLock
            caller.ensureActive()
            if (!current() || row.uploadStatus != UploadStatus.PENDING ||
                row != item && row != item.copy(localAvailable = false)
            ) return@withUploadLock
            if (!row.localAvailable || !File(row.filePath).isFile) {
                dao.updateUploadStatus(row.id, UploadStatus.FAILED, null)
                return@withUploadLock
            }

            // The DAO can write the row before its flow refresh returns.
            claimed = true
            dao.updateUploadStatus(row.id, UploadStatus.UPLOADING, null)
        }
        caller.ensureActive()
        if (!claimed || !current()) return null
        caller.ensureActive()

        val result = send()
        if (result is DriveResult.Success) {
            RetentionManager.withUploadLock {
                dao.updateUploadStatus(item.id, UploadStatus.UPLOADED, result.value)
                claimed = false
            }
            // A receipt error must never undo a verified upload.
            try {
                acknowledge()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The database already holds the verified Drive ID. Keep processing the queue.
                Log.w("Perch:Backup", "Could not clear the receipt for a completed upload")
            }
        }
        result
    } finally {
        if (claimed) {
            RetentionManager.withUploadLock {
                val row = dao.getRecordingById(item.id)
                if (row?.uploadStatus == UploadStatus.UPLOADING &&
                    row.filePath == item.filePath && row.createdAtTimestamp == item.createdAtTimestamp
                ) {
                    dao.updateUploadStatus(item.id, UploadStatus.PENDING, null)
                }
            }
        }
    }
    caller.ensureActive()
    return outcome.takeIf { current() }
}

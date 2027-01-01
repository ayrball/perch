package com.perch.cam.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class RecordingSummary(
    val lastEnded: Long?,
    val waiting: Int,
    val localOnly: Int,
    val bytes: Long,
    val uploaded: Int = 0
) {
    companion object {
        fun of(items: List<RecordingItem>): RecordingSummary {
            var waiting = 0
            var localOnly = 0
            var bytes = 0L
            var uploaded = 0
            for (item in items) {
                val hasDriveCopy = item.hasDriveCopy
                if (hasDriveCopy) uploaded++
                if (!item.localAvailable) continue
                bytes += item.fileSizeBytes
                when (item.uploadStatus) {
                    UploadStatus.PENDING, UploadStatus.UPLOADING -> waiting++
                    UploadStatus.FAILED, UploadStatus.PRIVATE_LOCAL -> localOnly++
                    UploadStatus.UPLOADED -> if (!hasDriveCopy) localOnly++
                }
            }
            return RecordingSummary(items.maxOfOrNull { it.endedAt }, waiting, localOnly, bytes, uploaded)
        }
    }
}

interface RecordingDao {
    fun getAllRecordings(): Flow<List<RecordingItem>>

    /** Fakes expose the full list. A DAO with a capped list must override this. */
    fun recordingSummary(): Flow<RecordingSummary> = getAllRecordings().map { RecordingSummary.of(it) }

    suspend fun getRecordingsByStatus(status: UploadStatus): List<RecordingItem>

    suspend fun getLocalRecordings(): List<RecordingItem>

    suspend fun countByStatus(status: UploadStatus): Int

    /** Local or valid Drive copies, descending by ID, strictly below [before] when supplied. */
    suspend fun availableRecordings(before: Long?, limit: Int): List<RecordingItem> = emptyList()

    suspend fun getRecordingById(id: Long): RecordingItem?

    /** Recordings that overlap [from] (inclusive) to [to] (exclusive), newest first. */
    suspend fun recordingsBetween(from: Long, to: Long): List<RecordingItem>

    /** Forgets Drive copies that no longer exist, except uploads newer than [uploadedBefore]. */
    suspend fun forgetDriveCopies(existingIds: Set<String>, uploadedBefore: Long)

    suspend fun insertRecording(item: RecordingItem): Long

    suspend fun updateRecording(item: RecordingItem)

    suspend fun updateUploadStatus(id: Long, status: UploadStatus, driveId: String?)

    /** Atomically mark all uploaded rows for this exact Drive ID as failed and clear their ID. */
    suspend fun retireUploadedCopies(driveId: String): Unit

    /** Puts every in-flight upload back in the queue (used after a crash/kill mid-upload). */
    suspend fun resetStuckUploads()

    suspend fun markLocalDeleted(id: Long)

    /** Drops history rows whose local file is gone and that are older than [olderThanTimestamp]. */
    suspend fun deleteHistoryOlderThan(olderThanTimestamp: Long)

    suspend fun deleteRecording(item: RecordingItem)

    /** Every file path the database knows about, whether or not the file still exists. */
    suspend fun allFilePaths(): Set<String>

    suspend fun confirmRecordingPath(path: String): Boolean = path in allFilePaths()

    /** Bytes of recordings still on the phone, summed over every row (not just the listed ones). */
    suspend fun localBytesUsed(): Long

    /** Live version of [localBytesUsed] for the UI. */
    fun getTotalStorageUsed(): Flow<Long?>
}

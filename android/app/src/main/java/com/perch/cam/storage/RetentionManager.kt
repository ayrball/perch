package com.perch.cam.storage

import android.util.Log
import com.perch.cam.PerchApp
import com.perch.cam.data.MOTION_RECORDING_PREFIX
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.RecordingDao
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

// A crash or concurrent scan can precede quiet discard registration. Only a normal
// completion can authorize backup of a segment started in motion mode.
internal fun orphanUploadStatus(fileName: String): UploadStatus =
    if (fileName.startsWith(MOTION_RECORDING_PREFIX)) UploadStatus.PRIVATE_LOCAL else UploadStatus.PENDING

/**
 * Keeps the recordings folder inside the configured size budget so a 24/7 camera never fills
 * the phone. Safe to call often and from several places; runs are serialized.
 */
class RetentionManager(
    private val recordingDao: RecordingDao,
    private val preferences: PerchPreferences,
    private val recordingDir: File,
    markerDir: File? = null
) {
    private val tag = "Perch:Retention"

    private val exclusions = if (markerDir == null) defaultExclusions else quietDiscard { markerDir }

    companion object {
        private fun quietDiscard(directory: () -> File) = QuietDiscard(
            markerDir = directory,
            warn = { Log.w("Perch:Retention", it) }
        )

        // Resolve Android storage only inside the IO worker, never during registration.
        private val defaultExclusions = quietDiscard {
            File(checkNotNull(PerchApp.instance.noBackupFilesDir), "quiet-discard")
        }

        internal fun registerQuiet(file: File) = defaultExclusions.register(file)

        internal suspend fun discardQuiet(file: File) = withContext(Dispatchers.IO + NonCancellable) {
            mutex.withLock { defaultExclusions.finish(file) }
        }

        // One lock for every instance: the service, each finished segment and the upload worker
        // all create their own RetentionManager and must not act on stale snapshots in parallel.
        private val mutex = Mutex()

        /** Serialize upload state changes with eviction. Keep Drive calls outside this block. */
        internal suspend fun <T> withUploadLock(change: suspend () -> T): T =
            withContext(NonCancellable) { mutex.withLock { change() } }

        /** Persist this before the Drive request. A killed worker cannot leave a stale
         * UPLOADED flag authorizing local delete-after-upload. Never hold the lock over I/O to Drive. */
        suspend fun retireDriveCopy(dao: RecordingDao, driveId: String) = mutex.withLock {
            dao.getRecordingsByStatus(UploadStatus.UPLOADED).filter { it.driveFileId == driveId }.forEach {
                dao.updateUploadStatus(it.id, UploadStatus.FAILED, null)
            }
        }

        private const val BYTES_PER_GB = 1024L * 1024L * 1024L
        private val HISTORY_KEEP_MS = TimeUnit.DAYS.toMillis(90)
        private val ORPHAN_MIN_AGE_MS = TimeUnit.HOURS.toMillis(2)
    }

    data class Result(val deletedFiles: Int, val freedBytes: Long)

    suspend fun enforce(requiredBytes: Long = StorageBudget.FLOOR_BYTES): Result = mutex.withLock {
        withContext(Dispatchers.IO) {
            val settings = preferences.settingsFlow.value
            val policy = RetentionPolicy(
                limitBytes = settings.maxStorageGb.coerceAtLeast(1) * BYTES_PER_GB,
                minFreeBytes = maxOf(StorageBudget.FLOOR_BYTES, requiredBytes),
                deleteAfterUpload = settings.deleteAfterUpload && settings.googleDriveConnected
            )

            reconcileMissingFiles()

            val free = recordingDir.usableSpace
            val indexed = recordingDao.getLocalRecordings()
            // Under pressure plan with real lengths, including later candidates if an early
            // file was truncated. Ordinary background passes can use the cheaper index.
            val underPressure = free < policy.minFreeBytes || indexed.sumOf { it.fileSizeBytes } > policy.limitBytes
            val local = if (!underPressure) indexed else indexed.map {
                it.copy(fileSizeBytes = File(it.filePath).length())
            }
            val planned = RetentionPlanner.plan(local, free, policy)
            // Do not sacrifice the only copies for a reservation that cannot succeed.
            val victims = if (planned.sumOf { it.fileSizeBytes } < policy.minFreeBytes - free) {
                // The owner's size cap and delete-after-upload rule still apply.
                RetentionPlanner.plan(local, free, policy.copy(minFreeBytes = 0))
            } else planned

            var deleted = 0
            var freed = 0L
            for (item in victims) {
                val file = File(item.filePath)
                if (file.exists() && !file.delete()) {
                    Log.w(tag, "Could not delete recording. Will retry on the next pass")
                    continue
                }
                recordingDao.markLocalDeleted(item.id)
                deleted++
                freed += item.fileSizeBytes
                if (item.uploadStatus != UploadStatus.UPLOADED) {
                    Log.w(tag, "Storage limit reached. Removed a recording before backup")
                }
            }

            recoverOrphanFiles(recordingDao.allFilePaths().map { File(it).absolutePath }.toSet())
            recordingDao.deleteHistoryOlderThan(System.currentTimeMillis() - HISTORY_KEEP_MS)

            if (deleted > 0) Log.d(tag, "Retention removed $deleted files (${freed / 1024 / 1024} MB)")
            Result(deleted, freed)
        }
    }

    /** Rows that claim a local file which no longer exists (manual deletion, crash) are corrected. */
    private suspend fun reconcileMissingFiles() {
        for (item in recordingDao.getLocalRecordings()) {
            if (item.uploadStatus == UploadStatus.UPLOADING) continue
            if (!File(item.filePath).exists()) recordingDao.markLocalDeleted(item.id)
        }
    }

    /** Frees space if needed and reports whether [requiredBytes] are now free. */
    suspend fun ensureFreeSpace(requiredBytes: Long): Boolean {
        enforce(requiredBytes)
        return recordingDir.usableSpace >= requiredBytes
    }

    /**
     * Segments without a database row (the app was killed mid-segment, or indexing failed) used to
     * be deleted. They can hold the only footage of whatever happened, so they are indexed as
     * "recovered" instead. New motion orphans stay local and count toward the cap. Empty files
     * carry nothing and are removed. Files younger than [ORPHAN_MIN_AGE_MS] are skipped: one of
     * them is the segment being written right now.
     */
    private suspend fun recoverOrphanFiles(known: Set<String>) {
        val cutoff = System.currentTimeMillis() - ORPHAN_MIN_AGE_MS
        val bitrate = preferences.settingsFlow.value.videoQuality.bitrateBps
        val orphans = recordingDir.listFiles { f -> f.isFile && f.extension.equals("mp4", ignoreCase = true) }
            ?.filter { it.absolutePath !in known && it.lastModified() < cutoff }
            .orEmpty()
        for (file in orphans) {
            if (exclusions.excludes(file)) continue
            if (file.length() == 0L) {
                if (file.delete()) Log.d(tag, "Removed empty orphan")
                continue
            }
            recordingDao.insertRecording(
                RecordingItem(
                    filePath = file.absolutePath,
                    fileName = file.name,
                    // The real length is unknown without parsing the file; estimate from size.
                    durationSeconds = file.length() * 8 / bitrate.coerceAtLeast(1),
                    fileSizeBytes = file.length(),
                    createdAtTimestamp = file.lastModified(),
                    uploadStatus = orphanUploadStatus(file.name),
                    recovered = true
                )
            )
            Log.w(tag, "Recovered unindexed segment")
        }
    }
}

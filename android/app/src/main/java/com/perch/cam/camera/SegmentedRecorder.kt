package com.perch.cam.camera

import android.content.Context
import android.util.Log
import com.perch.cam.PerchApp
import com.perch.cam.backup.BackupScheduler
import com.perch.cam.data.MOTION_RECORDING_PREFIX
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.RecordMode
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import com.perch.cam.storage.RetentionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

internal fun recordingFileName(startedAtMs: Long, mode: RecordMode): String {
    val prefix = when (mode) {
        RecordMode.MOTION -> MOTION_RECORDING_PREFIX
        RecordMode.CONTINUOUS -> "PERCH_"
    }
    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(startedAtMs))
    return "${prefix}${timestamp}_${UUID.randomUUID()}.mp4"
}

internal fun Segment<File>.recordingItem(status: UploadStatus) = RecordingItem(
    filePath = file.absolutePath,
    fileName = file.name,
    durationSeconds = durationSeconds,
    fileSizeBytes = file.length(),
    uploadStatus = status,
    recovered = status == UploadStatus.PRIVATE_LOCAL,
    hasMotion = hadMotion,
    hasFace = hadPerson,
    startedAtTimestamp = startedAtMs
)

internal fun UploadStatus.scheduleIfPending(schedule: () -> Unit) {
    if (this == UploadStatus.PENDING) schedule()
}

class SegmentedRecorder(
    private val context: Context,
    private val backupScheduler: BackupScheduler
) {
    private val tag = "Perch:SegmentedRecorder"
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recordingDir = recordingDirectory(context)
    private val retention by lazy {
        RetentionManager(PerchApp.instance.database.recordingDao(), PerchPreferences(context), recordingDir)
    }

    companion object {
        /** Where finished and in-progress mp4 segments live. */
        fun recordingDirectory(context: Context): File =
            File(context.getExternalFilesDir(null) ?: context.filesDir, "recordings")
    }

    init {
        if (!recordingDir.exists()) {
            recordingDir.mkdirs()
        }
    }

    fun createNextRecordingFile(startedAtMs: Long, mode: RecordMode): File =
        File(recordingDir, recordingFileName(startedAtMs, mode))

    internal fun onSegmentCompleted(segment: Segment<File>, status: UploadStatus) {
        val file = segment.file
        if (!file.exists() || file.length() == 0L) {
            Log.w(tag, "Segment completed but file was empty or missing")
            return
        }

        val recordingItem = segment.recordingItem(status)

        Log.d(tag, "Saving recording segment")

        coroutineScope.launch {
            val indexed = indexSegment(
                insert = { PerchApp.instance.database.recordingDao().insertRecording(recordingItem) },
                known = { PerchApp.instance.database.recordingDao().confirmRecordingPath(recordingItem.filePath) },
                delay = { delay(it) }
            )
            if (!indexed) {
                // Leave the file on disk for orphan recovery.
                Log.e(tag, "Could not index segment")
                return@launch
            }

            try {
                recordingItem.uploadStatus.scheduleIfPending {
                    val settings = PerchPreferences(context).settingsFlow.value
                    if (settings.autoUpload && settings.googleDriveConnected) {
                        backupScheduler.scheduleImmediateBackup()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(tag, "Could not schedule backup")
            }

            try {
                retention.enforce()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(tag, "Could not enforce retention")
            }
        }
    }

    /** Block recovery immediately, then remove the quiet file under the retention lock. */
    fun discard(file: File) {
        RetentionManager.registerQuiet(file)
        coroutineScope.launch { RetentionManager.discardQuiet(file) }
    }

    fun getRecordingsDirectory(): File = recordingDir

    fun freeBytes(): Long = recordingDir.usableSpace

    /** Runs retention now and reports whether there is room for the next segment. */
    suspend fun makeRoomForNextSegment(requiredBytes: Long): Boolean =
        retention.ensureFreeSpace(requiredBytes)
}

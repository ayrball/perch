package com.perch.cam.data

enum class UploadStatus {
    PENDING,
    UPLOADING,
    UPLOADED,
    FAILED
}

enum class AlertType {
    MOTION,
    FACE_STRANGER,
    FACE_RECOGNIZED,
    TAMPER,
    PET,
    /** Something about the camera itself: storage full, offline for a while, etc. */
    SYSTEM
}

data class RecordingItem(
    val id: Long = 0,
    val filePath: String,
    val fileName: String,
    val durationSeconds: Long,
    val fileSizeBytes: Long,
    val createdAtTimestamp: Long = System.currentTimeMillis(),
    val uploadStatus: UploadStatus = UploadStatus.PENDING,
    val driveFileId: String? = null,
    val thumbnailPath: String? = null,
    val hasMotion: Boolean = false,
    val hasFace: Boolean = false,
    /** False once the local mp4 was removed by the retention policy (the history row is kept). */
    val localAvailable: Boolean = true,
    /**
     * Found on disk without a database row (the app was killed mid-segment, or indexing failed)
     * and indexed afterwards instead of deleted. It may not play back if it was cut off.
     */
    val recovered: Boolean = false
)

data class AlertEvent(
    val id: Long = 0,
    val type: AlertType,
    val title: String,
    val description: String,
    val timestamp: Long = System.currentTimeMillis(),
    val snapshotPath: String? = null,
    val faceCount: Int = 0,
    val confidence: Float = 0.0f
)

package com.perch.cam.data

enum class UploadStatus {
    PENDING,
    UPLOADING,
    UPLOADED,
    FAILED,
    /** Recovered motion footage without a confirmed save decision. Never queue for backup. */
    PRIVATE_LOCAL
}

internal const val MOTION_RECORDING_PREFIX = "PERCH_MOTION_"

enum class AlertType {
    MOTION,
    FACE_STRANGER,
    FACE_RECOGNIZED,
    TAMPER,
    PET,
    PERSON,
    VEHICLE,
    /** Perch spoke to somebody who stayed in view. */
    GREETING,
    /** A visitor left a spoken message. */
    MESSAGE,
    /** Something about the camera itself: storage full, offline for a while, etc. */
    SYSTEM
}

/** What this phone does. Nothing starts until the user has chosen. */
enum class PhoneRole { UNSET, CAMERA, VIEWER }

enum class RecordMode {
    /** Keep only the parts where something happens. */
    MOTION,
    /** Keep everything. */
    CONTINUOUS
}

enum class ViewerMode { WALL, DAY }

/** Which camera events a viewer phone shows as a notification. */
enum class ViewerAlerts { ALL, PEOPLE, OFF }

private val DRIVE_FILE_ID = Regex("[A-Za-z0-9_-]{1,200}")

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
    val recovered: Boolean = false,
    /** When the video begins; 0 in rows from older builds, which only stored when it was saved. */
    val startedAtTimestamp: Long = 0
) {
    // Legacy forgetDriveCopies could clear the ID without changing UPLOADED.
    val hasDriveCopy: Boolean
        get() = uploadStatus == UploadStatus.UPLOADED && driveFileId != null && DRIVE_FILE_ID.matches(driveFileId)

    val startedAt: Long
        get() = if (startedAtTimestamp > 0) startedAtTimestamp else createdAtTimestamp - durationSeconds * 1000
    val endedAt: Long get() = startedAt + durationSeconds * 1000
}

data class AlertEvent(
    val id: Long = 0,
    val type: AlertType,
    val title: String,
    val description: String,
    val timestamp: Long = System.currentTimeMillis(),
    val snapshotPath: String? = null,
    val faceCount: Int = 0,
    val confidence: Float = 0.0f,
    /** Private visitor audio basename only. Never export it. */
    @Transient val visitorFileName: String? = null
) {
    /** The same visit as an event before it, so not worth another notification. */
    val isOngoing: Boolean get() = description == ONGOING

    companion object {
        const val ONGOING = "Still there"
    }
}

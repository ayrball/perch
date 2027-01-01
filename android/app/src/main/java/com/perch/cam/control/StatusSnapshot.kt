package com.perch.cam.control

import com.perch.cam.camera.CameraEngine
import com.perch.cam.data.AlertEvent
import com.perch.cam.detection.DetectedObject
import com.perch.cam.detection.ObjectKind

data class BatteryInfo(val percent: Int, val charging: Boolean, val temperatureC: Float)

data class StorageInfo(val usedBytes: Long, val limitBytes: Long, val freeBytes: Long)

data class BackupInfo(
    /** "disconnected" | "connected" | "needs_auth" */
    val state: String,
    val account: String,
    val autoUpload: Boolean,
    val intervalMinutes: Int,
    val pending: Int,
    val uploaded: Int,
    val quotaUsedBytes: Long?,
    val quotaTotalBytes: Long?,
    val issue: String? = null
)

/** Everything `GET /api/status` reports. See docs/CONTROL_API.md for the wire format. */
data class StatusSnapshot(
    val deviceName: String,
    val cameraId: String,
    val cameraName: String,
    /** Every address this phone has now, so a paired viewer keeps up when one changes. */
    val hosts: List<String>,
    val recordMode: String,
    val savingClip: Boolean,
    val lastClipAt: Long?,
    val viewers: Int,
    val timestamp: Long,
    val recording: Boolean,
    val recordingSeconds: Long,
    val segmentMinutes: Int,
    val streaming: Boolean,
    val streamState: String,
    val motion: Boolean,
    val objects: List<DetectedObject>,
    val flashlight: Boolean,
    val camera: String,
    /** What is recorded now, which can be lower than the setting. */
    val videoQuality: String,
    val supportedQualities: List<String>,
    /** Recording was paused by somebody; the live view goes on. */
    val paused: Boolean,
    val night: Boolean,
    val zoom: Float,
    val exposure: Int,
    val limits: CameraEngine.Limits,
    /** Live sound is available: allowed in the settings, and by the phone. */
    val canHear: Boolean,
    /** Somebody is listening or talking through the phone now. */
    val inCall: Boolean,
    val speaking: Boolean,
    val throttled: Boolean,
    val sirenActive: Boolean,
    val battery: BatteryInfo,
    val storage: StorageInfo,
    val backup: BackupInfo,
    /** Where viewers on other networks find this phone; null when it is only for home. */
    val service: String?,
    val autoRestarts: Int = 0,
    val lastAutoRestart: String? = null,
    val cameraUnavailable: Boolean = false,
    val recordingGap: Boolean = false
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "deviceName" to deviceName,
        "cameraId" to cameraId,
        "cameraName" to cameraName,
        "hosts" to hosts,
        "recordMode" to recordMode,
        "savingClip" to savingClip,
        "lastClipAt" to lastClipAt,
        "viewers" to viewers,
        "timestamp" to timestamp,
        "recording" to recording,
        "cameraUnavailable" to cameraUnavailable,
        "recordingSeconds" to recordingSeconds,
        "segmentMinutes" to segmentMinutes,
        "streaming" to streaming,
        "streamState" to streamState,
        "motion" to motion,
        "people" to objects.count { it.kind == ObjectKind.PERSON },
        "objects" to objects.map {
            mapOf("kind" to it.kind.wire, "x" to it.box.x, "y" to it.box.y, "w" to it.box.w, "h" to it.box.h)
        },
        "flashlight" to flashlight,
        "camera" to camera,
        "videoQuality" to videoQuality,
        "supportedQualities" to supportedQualities,
        "paused" to paused,
        "night" to night,
        "zoom" to zoom,
        "exposure" to exposure,
        "limits" to mapOf(
            "minZoom" to limits.minZoom, "maxZoom" to limits.maxZoom,
            "minExposure" to limits.minExposure, "maxExposure" to limits.maxExposure,
            "light" to limits.hasLight
        ),
        "canHear" to canHear,
        "inCall" to inCall,
        "speaking" to speaking,
        "throttled" to throttled,
        "sirenActive" to sirenActive,
        "battery" to mapOf(
            "percent" to battery.percent,
            "charging" to battery.charging,
            "temperatureC" to battery.temperatureC
        ),
        "storage" to mapOf(
            "usedBytes" to storage.usedBytes,
            "limitBytes" to storage.limitBytes,
            "freeBytes" to storage.freeBytes
        ),
        "backup" to mapOf(
            "state" to backup.state,
            "account" to backup.account,
            "autoUpload" to backup.autoUpload,
            "intervalMinutes" to backup.intervalMinutes,
            "pending" to backup.pending,
            "uploaded" to backup.uploaded,
            "quotaUsedBytes" to backup.quotaUsedBytes,
            "issue" to backup.issue,
            "quotaTotalBytes" to backup.quotaTotalBytes
        ),
        "autoRestarts" to autoRestarts,
        "lastAutoRestart" to lastAutoRestart,
        "service" to service
    ).apply {
        if (recordingGap && !paused && !recording && !cameraUnavailable) put("recordingGap", true)
    }
}

fun AlertEvent.toJsonMap(): Map<String, Any?> = linkedMapOf(
    "id" to id,
    "type" to type.name,
    "title" to title,
    "description" to description,
    "timestamp" to timestamp,
    "people" to faceCount,
    "ongoing" to isOngoing,
    "hasSnapshot" to (snapshotPath != null)
)

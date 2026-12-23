package com.perch.cam.viewer

import com.perch.cam.control.RemoteSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.VideoQuality

/** The parts of `GET /api/status` that the viewer shows. */
data class CameraStatus(
    val cameraId: String,
    val name: String,
    val hosts: List<String>,
    val motion: Boolean,
    val people: Int,
    val flashlight: Boolean,
    val siren: Boolean,
    val recording: Boolean,
    val batteryPercent: Int,
    val batteryTemperature: Double,
    val storageUsed: Long,
    val storageLimit: Long
) {
    companion object {
        fun from(m: Map<String, Any?>): CameraStatus? {
            val battery = m["battery"] as? Map<*, *>
            val storage = m["storage"] as? Map<*, *>
            return CameraStatus(
                cameraId = m["cameraId"] as? String ?: return null,
                name = (m["cameraName"] as? String).orEmpty(),
                hosts = (m["hosts"] as? List<*>).orEmpty().filterIsInstance<String>().filter(PairingCode::isHost).take(8),
                motion = m["motion"] == true,
                people = (m["faceCount"] as? Number)?.toInt() ?: 0,
                flashlight = m["flashlight"] == true,
                siren = m["sirenActive"] == true,
                recording = m["recording"] == true,
                batteryPercent = (battery?.get("percent") as? Number)?.toInt() ?: 0,
                batteryTemperature = (battery?.get("temperatureC") as? Number)?.toDouble() ?: 0.0,
                storageUsed = (storage?.get("usedBytes") as? Number)?.toLong() ?: 0L,
                storageLimit = (storage?.get("limitBytes") as? Number)?.toLong() ?: 0L
            )
        }
    }
}

enum class EventKind { PERSON, MOTION, SYSTEM }

enum class ClipState {
    READY, RECORDING, DRIVE_ONLY, DELETED, NONE;

    companion object {
        fun from(wire: Any?) = entries.firstOrNull { it.name.equals(wire as? String, ignoreCase = true) } ?: NONE
    }
}

data class CameraEvent(
    val cameraId: String,
    val id: Long,
    val kind: EventKind,
    val title: String,
    val description: String,
    val timestamp: Long,
    val hasSnapshot: Boolean,
    val clipState: ClipState,
    val clipId: Long?,
    val clipStart: Long,
    val clipBackedUp: Boolean,
    val driveFileId: String?
) {
    val key: String get() = "$cameraId/$id"

    companion object {
        private val DRIVE_ID = Regex("[A-Za-z0-9_-]{1,200}")

        fun from(cameraId: String, m: Map<String, Any?>): CameraEvent? {
            val type = m["type"] as? String ?: return null
            return CameraEvent(
                cameraId = cameraId,
                id = m["id"] as? Long ?: return null,
                kind = when {
                    type.startsWith("FACE") -> EventKind.PERSON
                    type == "SYSTEM" -> EventKind.SYSTEM
                    else -> EventKind.MOTION
                },
                title = (m["title"] as? String).orEmpty(),
                description = (m["description"] as? String).orEmpty(),
                timestamp = m["timestamp"] as? Long ?: return null,
                hasSnapshot = m["hasSnapshot"] == true,
                clipState = ClipState.from(m["clipState"]),
                clipId = m["clipId"] as? Long,
                clipStart = m["clipStart"] as? Long ?: 0L,
                clipBackedUp = m["clipBackedUp"] == true,
                driveFileId = (m["driveFileId"] as? String)?.takeIf(DRIVE_ID::matches)
            )
        }
    }
}

fun remoteSettingsFrom(m: Map<String, Any?>): RemoteSettings? {
    return RemoteSettings(
        cameraName = m["cameraName"] as? String ?: return null,
        recordMode = RecordMode.entries.firstOrNull { it.name == m["recordMode"] } ?: return null,
        motionSensitivity = (m["motionSensitivity"] as? Number)?.toFloat() ?: return null,
        videoQuality = VideoQuality.parseOrNull(m["videoQuality"] as? String) ?: return null,
        driveKeepDays = (m["driveKeepDays"] as? Number)?.toInt() ?: return null,
        driveMaxGb = (m["driveMaxGb"] as? Number)?.toInt() ?: return null,
        alertsPeopleOnly = m["alertsPeopleOnly"] == true,
        recordAudio = m["recordAudio"] == true,
        driveConnected = m["driveConnected"] == true
    )
}

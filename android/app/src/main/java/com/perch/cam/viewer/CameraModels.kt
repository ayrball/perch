package com.perch.cam.viewer

import com.perch.cam.away.ServiceAddress
import com.perch.cam.detection.Box
import com.perch.cam.detection.ObjectKind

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
    val storageLimit: Long,
    val objects: List<Pair<ObjectKind, Box>> = emptyList(),
    val night: Boolean = false,
    val paused: Boolean = false,
    val quality: String = "",
    val supportedQualities: List<String> = emptyList(),
    val zoom: Float = 1f,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val exposure: Int = 0,
    val minExposure: Int = 0,
    val maxExposure: Int = 0,
    val hasLight: Boolean = false,
    val canHear: Boolean = false,
    val speaking: Boolean = false,
    val access: String = "owner",
    val charging: Boolean = false,
    val freeBytes: Long? = null,
    val throttled: Boolean = false,
    val backupState: String = "",
    val backupQueue: Int = 0,
    val lastClip: Long? = null,
    val service: String? = null,
    val autoRestarts: Int = 0,
    val lastAutoRestart: String? = null
) {
    companion object {
        fun from(m: Map<String, Any?>): CameraStatus? {
            val backup = m["backup"] as? Map<*, *>
            val battery = m["battery"] as? Map<*, *>
            val storage = m["storage"] as? Map<*, *>
            val limits = m["limits"] as? Map<*, *>
            fun limit(key: String, default: Float) = (limits?.get(key) as? Number)?.toFloat() ?: default
            return CameraStatus(
                cameraId = m["cameraId"] as? String ?: return null,
                name = (m["cameraName"] as? String).orEmpty(),
                hosts = (m["hosts"] as? List<*>).orEmpty().filterIsInstance<String>().filter(PairingCode::isHost).take(8),
                motion = m["motion"] == true,
                people = (m["people"] as? Number)?.toInt() ?: 0,
                flashlight = m["flashlight"] == true,
                siren = m["sirenActive"] == true,
                recording = m["recording"] == true,
                batteryPercent = (battery?.get("percent") as? Number)?.toInt() ?: 0,
                batteryTemperature = (battery?.get("temperatureC") as? Number)?.toDouble() ?: 0.0,
                storageUsed = (storage?.get("usedBytes") as? Number)?.toLong() ?: 0L,
                storageLimit = (storage?.get("limitBytes") as? Number)?.toLong() ?: 0L,
                objects = (m["objects"] as? List<*>).orEmpty().mapNotNull(::objectFrom),
                night = m["night"] == true,
                paused = m["paused"] == true,
                quality = (m["videoQuality"] as? String).orEmpty(),
                supportedQualities = (m["supportedQualities"] as? List<*>).orEmpty().filterIsInstance<String>(),
                zoom = (m["zoom"] as? Number)?.toFloat() ?: 1f,
                minZoom = limit("minZoom", 1f),
                maxZoom = limit("maxZoom", 1f),
                exposure = (m["exposure"] as? Number)?.toInt() ?: 0,
                minExposure = limit("minExposure", 0f).toInt(),
                maxExposure = limit("maxExposure", 0f).toInt(),
                hasLight = limits?.get("light") == true,
                canHear = m["canHear"] == true,
                speaking = m["speaking"] == true,
                access = m["access"] as? String ?: "owner",
                charging = battery?.get("charging") == true,
                freeBytes = (storage?.get("freeBytes") as? Number)?.toLong(),
                throttled = m["throttled"] == true,
                backupState = backup?.get("issue") as? String ?: if (backup?.get("state") == "connected" && backup["autoUpload"] == false) "off" else (backup?.get("state") as? String).orEmpty(),
                backupQueue = (backup?.get("pending") as? Number)?.toInt() ?: 0,
                lastClip = (m["lastClipAt"] as? Number)?.toLong(),
                autoRestarts = (m["autoRestarts"] as? Number)?.toInt() ?: 0,
                lastAutoRestart = m["lastAutoRestart"] as? String,
                service = ServiceAddress.clean(m["service"] as? String)
            )
        }

        private fun objectFrom(raw: Any?): Pair<ObjectKind, Box>? {
            val m = raw as? Map<*, *> ?: return null
            val kind = ObjectKind.entries.firstOrNull { it.wire == m["kind"] } ?: return null
            fun part(key: String) = (m[key] as? Number)?.toFloat()
            return kind to Box(part("x") ?: return null, part("y") ?: return null, part("w") ?: return null, part("h") ?: return null)
        }
    }
}

enum class EventKind { PERSON, MOTION, PET, VEHICLE, MESSAGE, SYSTEM }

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
    val driveFileId: String?,
    /** The same visit as an event before it. */
    val ongoing: Boolean = false,
    /** Perch spoke to somebody. */
    val isGreeting: Boolean = false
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
                    type == "PERSON" || type.startsWith("FACE") -> EventKind.PERSON
                    type == "PET" -> EventKind.PET
                    type == "VEHICLE" -> EventKind.VEHICLE
                    type == "MESSAGE" -> EventKind.MESSAGE
                    type == "GREETING" -> EventKind.SYSTEM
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
                driveFileId = (m["driveFileId"] as? String)?.takeIf(DRIVE_ID::matches),
                ongoing = m["ongoing"] == true,
                isGreeting = type == "GREETING"
            )
        }
    }
}

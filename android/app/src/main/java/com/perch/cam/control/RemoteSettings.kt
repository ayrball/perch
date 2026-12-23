package com.perch.cam.control

import com.perch.cam.camera.NightMode
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.VideoQuality

/** One camera setting that a paired viewer can see and change. */
class RemoteField(
    val name: String,
    val read: (PerchSettings) -> Any?,
    /** Null when the value is not allowed. */
    val write: (PerchSettings, Any?) -> PerchSettings?
)

/**
 * A camera's settings as a viewer sees them. [values] holds only the fields in [FIELDS]; tokens and
 * the Google account name never leave the camera.
 */
data class RemoteSettings(
    val values: PerchSettings,
    /** The camera phone allows Perch to use its microphone. Only the phone itself can ask for that. */
    val micAllowed: Boolean = false,
    /** Google sign-in happens on the camera phone. */
    val driveConnected: Boolean = false
) {
    fun toJsonMap(): Map<String, Any?> =
        FIELDS.associate { it.name to it.read(values) } + mapOf("micAllowed" to micAllowed, "driveConnected" to driveConnected)

    sealed interface Parsed {
        data class Valid(val change: (PerchSettings) -> PerchSettings) : Parsed
        data class Invalid(val message: String) : Parsed
    }

    companion object {
        const val MAX_NAME_LENGTH = 40

        val FIELDS = listOf(
            RemoteField("cameraName", { it.cameraName }) { s, v ->
                (v as? String)?.let(::cleanName)?.let { s.copy(cameraName = it) }
            },
            RemoteField("recordMode", { it.recordMode.name }) { s, v ->
                RecordMode.entries.firstOrNull { it.name == v }?.let { s.copy(recordMode = it) }
            },
            flag("motionDetection", { it.motionDetectionEnabled }) { s, v -> s.copy(motionDetectionEnabled = v) },
            RemoteField("motionSensitivity", { it.motionSensitivity }) { s, v ->
                (v as? Number)?.toFloat()?.takeIf { it in 0f..1f }?.let { s.copy(motionSensitivity = it) }
            },
            flag("objectDetection", { it.objectDetectionEnabled }) { s, v -> s.copy(objectDetectionEnabled = v) },
            RemoteField("videoQuality", { it.videoQuality.label }) { s, v ->
                VideoQuality.parseOrNull(v as? String)?.let { s.copy(videoQuality = it) }
            },
            RemoteField("nightMode", { it.nightMode.name }) { s, v ->
                NightMode.entries.firstOrNull { it.name == v }?.let { s.copy(nightMode = it) }
            },
            flag("nightLight", { it.nightLight }) { s, v -> s.copy(nightLight = v) },
            whole("driveKeepDays", 0..3650, { it.driveKeepDays }) { s, v -> s.copy(driveKeepDays = v) },
            whole("driveMaxGb", 0..100_000, { it.driveMaxGb }) { s, v -> s.copy(driveMaxGb = v) },
            whole("maxStorageGb", 1..512, { it.maxStorageGb }) { s, v -> s.copy(maxStorageGb = v) },
            flag("alertsPeopleOnly", { it.alertsPeopleOnly }) { s, v -> s.copy(alertsPeopleOnly = v) },
            flag("cameraNotifications", { it.pushNotificationsEnabled }) { s, v -> s.copy(pushNotificationsEnabled = v) },
            flag("recordAudio", { it.recordAudio }) { s, v -> s.copy(recordAudio = v) },
            flag("viewersCanHear", { it.viewersCanHear }) { s, v -> s.copy(viewersCanHear = v) },
            whole("speakerVolume", 10..100, { it.speakerVolume }) { s, v -> s.copy(speakerVolume = v) },
            flag("greeting", { it.greetingEnabled }) { s, v -> s.copy(greetingEnabled = v) },
            whole("greetingDelaySeconds", 3..600, { it.greetingDelaySeconds }) { s, v -> s.copy(greetingDelaySeconds = v) },
            RemoteField("greetingMessageId", { it.greetingMessageId }) { s, v ->
                (v as? String)?.takeIf { it.length <= 64 }?.let { s.copy(greetingMessageId = it) }
            },
            flag("takeMessages", { it.takeMessages }) { s, v -> s.copy(takeMessages = v) }
        )

        /** Unknown fields are refused, so a typo never looks like a saved change. */
        fun parse(body: Map<String, Any?>): Parsed {
            val changes = body.map { (key, value) ->
                val field = FIELDS.firstOrNull { it.name == key } ?: return Parsed.Invalid("Unknown setting")
                field.write(PerchSettings(), value) ?: return Parsed.Invalid("Invalid value for $key")
                field to value
            }
            return Parsed.Valid { start -> changes.fold(start) { s, (field, value) -> field.write(s, value) ?: s } }
        }

        /** What to send to a camera to get from one state to the other. */
        fun difference(old: PerchSettings, new: PerchSettings): Map<String, Any?> =
            FIELDS.filter { it.read(old) != it.read(new) }.associate { it.name to it.read(new) }

        /** Reads a camera's answer. A field this app does not know, or cannot read, is left at its default. */
        fun fromJson(m: Map<String, Any?>): RemoteSettings? {
            if (m["cameraName"] !is String) return null
            val values = FIELDS.fold(PerchSettings()) { s, f -> if (f.name in m) f.write(s, m[f.name]) ?: s else s }
            return RemoteSettings(values, m["micAllowed"] == true, m["driveConnected"] == true)
        }

        /** Null when nothing readable is left. */
        fun cleanName(raw: String): String? =
            raw.filter { !it.isISOControl() }.trim().take(MAX_NAME_LENGTH).trim().ifEmpty { null }

        private fun flag(name: String, read: (PerchSettings) -> Boolean, write: (PerchSettings, Boolean) -> PerchSettings) =
            RemoteField(name, read) { s, v -> (v as? Boolean)?.let { write(s, it) } }

        private fun whole(name: String, range: IntRange, read: (PerchSettings) -> Int, write: (PerchSettings, Int) -> PerchSettings) =
            RemoteField(name, read) { s, v ->
                (v as? Number)?.toLong()?.takeIf { it in range.first..range.last && it.toDouble() == (v as Number).toDouble() }
                    ?.let { write(s, it.toInt()) }
            }
    }
}

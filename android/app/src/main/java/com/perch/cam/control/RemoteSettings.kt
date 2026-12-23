package com.perch.cam.control

import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.VideoQuality

/** The camera settings a paired viewer can see. No tokens, and no Google account name. */
data class RemoteSettings(
    val cameraName: String,
    val recordMode: RecordMode,
    val motionSensitivity: Float,
    val videoQuality: VideoQuality,
    val driveKeepDays: Int,
    val driveMaxGb: Int,
    val alertsPeopleOnly: Boolean,
    /** Read-only: sound needs a permission that only the phone itself can ask for. */
    val recordAudio: Boolean,
    /** Read-only: Google sign-in happens on the camera phone. */
    val driveConnected: Boolean
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "cameraName" to cameraName,
        "recordMode" to recordMode.name,
        "motionSensitivity" to motionSensitivity,
        "videoQuality" to videoQuality.label,
        "driveKeepDays" to driveKeepDays,
        "driveMaxGb" to driveMaxGb,
        "alertsPeopleOnly" to alertsPeopleOnly,
        "recordAudio" to recordAudio,
        "driveConnected" to driveConnected
    )

    companion object {
        fun from(s: PerchSettings) = RemoteSettings(
            s.cameraName, s.recordMode, s.motionSensitivity, s.videoQuality,
            s.driveKeepDays, s.driveMaxGb, s.alertsPeopleOnly, s.recordAudio, s.googleDriveConnected
        )
    }
}

/** A validated, partial change: null fields stay as they are. */
data class RemoteSettingsChange(
    val cameraName: String? = null,
    val recordMode: RecordMode? = null,
    val motionSensitivity: Float? = null,
    val videoQuality: VideoQuality? = null,
    val driveKeepDays: Int? = null,
    val driveMaxGb: Int? = null,
    val alertsPeopleOnly: Boolean? = null
) {
    fun applyTo(s: PerchSettings): PerchSettings = s.copy(
        cameraName = cameraName ?: s.cameraName,
        recordMode = recordMode ?: s.recordMode,
        motionSensitivity = motionSensitivity ?: s.motionSensitivity,
        videoQuality = videoQuality ?: s.videoQuality,
        driveKeepDays = driveKeepDays ?: s.driveKeepDays,
        driveMaxGb = driveMaxGb ?: s.driveMaxGb,
        alertsPeopleOnly = alertsPeopleOnly ?: s.alertsPeopleOnly
    )

    sealed interface Parsed {
        data class Valid(val change: RemoteSettingsChange) : Parsed
        data class Invalid(val message: String) : Parsed
    }

    companion object {
        const val MAX_NAME_LENGTH = 40

        /** Unknown fields are refused, so a typo never looks like a saved change. */
        fun parse(body: Map<String, Any?>): Parsed {
            var change = RemoteSettingsChange()
            for ((key, value) in body) {
                change = when (key) {
                    "cameraName" -> (value as? String)?.let(::cleanName)?.let { change.copy(cameraName = it) }
                    "recordMode" -> RecordMode.entries.firstOrNull { it.name == value }?.let { change.copy(recordMode = it) }
                    "motionSensitivity" -> (value as? Number)?.toFloat()?.takeIf { it in 0f..1f }
                        ?.let { change.copy(motionSensitivity = it) }
                    "videoQuality" -> VideoQuality.parseOrNull(value as? String)?.let { change.copy(videoQuality = it) }
                    "driveKeepDays" -> whole(value, 0..3650)?.let { change.copy(driveKeepDays = it) }
                    "driveMaxGb" -> whole(value, 0..100_000)?.let { change.copy(driveMaxGb = it) }
                    "alertsPeopleOnly" -> (value as? Boolean)?.let { change.copy(alertsPeopleOnly = it) }
                    else -> return Parsed.Invalid("Unknown setting")
                } ?: return Parsed.Invalid("Invalid value for $key")
            }
            return Parsed.Valid(change)
        }

        /** Null when nothing readable is left. */
        fun cleanName(raw: String): String? =
            raw.filter { !it.isISOControl() }.trim().take(MAX_NAME_LENGTH).trim().ifEmpty { null }

        private fun whole(value: Any?, range: IntRange): Int? =
            (value as? Long)?.takeIf { it in range.first..range.last }?.toInt()
    }
}

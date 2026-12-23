package com.perch.cam.control

import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.RecordingItem

/** Finds the saved clip that shows an event. An event is listed before its clip is finished. */
class ClipMatcher(
    private val clips: List<RecordingItem>,
    private val currentClipStart: Long?,
    private val now: Long
) {
    /** [state]: `ready`, `recording`, `drive_only`, `deleted` or `none`. */
    data class Match(val state: String, val clip: RecordingItem? = null) {
        fun toJsonMap(): Map<String, Any?> = mapOf(
            "clipState" to state,
            "clipId" to clip?.id,
            "clipStart" to clip?.startedAt,
            "clipSeconds" to clip?.durationSeconds,
            "clipBytes" to clip?.fileSizeBytes,
            "clipBackedUp" to (clip?.driveFileId != null),
            "driveFileId" to clip?.driveFileId
        )
    }

    fun match(event: AlertEvent): Match {
        if (event.type == AlertType.SYSTEM) return Match("none")
        val at = event.timestamp
        val clip = clips.firstOrNull { at in (it.startedAt - SLACK_MS)..(it.endedAt + SLACK_MS) }
        return when {
            clip != null && clip.localAvailable -> Match("ready", clip)
            clip != null && clip.driveFileId != null -> Match("drive_only", clip)
            clip != null -> Match("deleted", clip)
            currentClipStart != null && at >= currentClipStart - SLACK_MS -> Match("recording")
            // Between the end of a clip and its database row.
            now - at < INDEXING_MS -> Match("recording")
            else -> Match("none")
        }
    }

    private companion object {
        const val SLACK_MS = 1_000L
        const val INDEXING_MS = 20_000L
    }
}

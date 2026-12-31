package com.perch.cam.control

import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus

/** Finds the saved clip that shows an event. An event is listed before its clip is finished. */
class ClipMatcher(
    clips: List<RecordingItem>,
    private val currentClipStart: Long?,
    private val now: Long
) {
    /** [state]: `ready`, `recording`, `drive_only`, `deleted` or `none`. */
    data class Match(val state: String, val clip: RecordingItem? = null) {
        fun forFamily(): Match = when {
            clip?.uploadStatus == UploadStatus.PRIVATE_LOCAL -> Match("none")
            state == "drive_only" || state == "deleted" -> Match("none")
            clip?.driveFileId != null -> copy(clip = clip.copy(driveFileId = null))
            else -> this
        }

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

    private val ordered = clips.sortedWith(compareBy<RecordingItem> { it.startedAt }.thenBy { it.id })

    // Stop the backward search once even the longest-reaching earlier clip is too old.
    private val latestEnd = LongArray(ordered.size).also { ends ->
        var latest = Long.MIN_VALUE
        ordered.forEachIndexed { i, clip ->
            latest = maxOf(latest, clip.endedAt)
            ends[i] = latest
        }
    }

    private fun savedClip(at: Long): RecordingItem? {
        // Find the first start after the event, including all ties at the event time.
        var low = 0
        var high = ordered.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (ordered[mid].startedAt <= at) low = mid + 1 else high = mid
        }

        // Whole-second durations can omit the last second. Prefer any exact match.
        var trailing: RecordingItem? = null
        for (i in low - 1 downTo 0) {
            if (latestEnd[i] < at - SLACK_MS) break
            val clip = ordered[i]
            if (at < clip.endedAt) return clip
            if (trailing == null && clip.endedAt >= at - SLACK_MS) trailing = clip
        }
        return trailing
    }

    fun match(event: AlertEvent): Match {
        if (event.type == AlertType.SYSTEM) return Match("none")
        val at = event.timestamp
        val clip = savedClip(at)
        return when {
            currentClipStart != null && at in currentClipStart..now &&
                (clip == null || currentClipStart > clip.startedAt) -> Match("recording")
            clip != null && clip.localAvailable -> Match("ready", clip)
            clip != null && clip.driveFileId != null -> Match("drive_only", clip)
            clip != null -> Match("deleted", clip)
            // Between the end of a clip and its database row.
            now - at in 0L until INDEXING_MS -> Match("recording")
            else -> Match("none")
        }
    }

    private companion object {
        const val SLACK_MS = 1_000L
        const val INDEXING_MS = 20_000L
    }
}

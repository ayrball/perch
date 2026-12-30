package com.perch.cam.viewer

import com.perch.cam.util.MiniJson
import java.io.IOException

data class RecordingEntry(
    val event: CameraEvent,
    val seconds: Long,
    val bytes: Long,
    val recovered: Boolean,
    val privateLocal: Boolean = false
)

data class RecordingPage(val items: List<RecordingEntry>, val nextBefore: Long?) {
    companion object {
        internal const val LIMIT = 50
        private val DRIVE_ID = Regex("[A-Za-z0-9_-]{1,200}")

        internal fun parse(cameraId: String, body: String, before: Long? = null): RecordingPage {
            val page = MiniJson.parseObject(body) ?: invalid()
            val rows = page["items"] as? List<*> ?: invalid()
            if (rows.size > LIMIT || "nextBefore" !in page) invalid()

            var upperBound = before
            val items = rows.map { raw ->
                val row = raw as? Map<*, *> ?: invalid()
                val id = row["clipId"] as? Long ?: invalid()
                val bound = upperBound
                if (id <= 0 || (bound != null && id >= bound)) invalid()
                upperBound = id
                entry(cameraId, id, row)
            }

            val next = page["nextBefore"]?.let { it as? Long ?: invalid() }
            if (next != null && next != items.lastOrNull()?.event?.clipId) invalid()
            return RecordingPage(items, next)
        }

        private fun entry(cameraId: String, id: Long, row: Map<*, *>): RecordingEntry {
            val start = row["clipStart"] as? Long ?: invalid()
            val seconds = row["clipSeconds"] as? Long ?: invalid()
            val bytes = row["clipBytes"] as? Long ?: invalid()
            if (start <= 0 || seconds < 0 || bytes < 0) invalid()
            val state = when (row["clipState"]) {
                "ready" -> ClipState.READY
                "drive_only" -> ClipState.DRIVE_ONLY
                else -> invalid()
            }
            val backedUp = row["clipBackedUp"] as? Boolean ?: invalid()
            val recovered = row["recovered"] as? Boolean ?: invalid()
            val privateLocal = if ("privateLocal" in row) row["privateLocal"] as? Boolean ?: invalid() else false
            if (privateLocal && (!recovered || state != ClipState.READY || backedUp)) invalid()
            if ("driveFileId" !in row) invalid()
            val driveId = row["driveFileId"]?.let { it as? String ?: invalid() }
            if (driveId != null && !DRIVE_ID.matches(driveId)) invalid()
            if (backedUp != (driveId != null) || (state == ClipState.DRIVE_ONLY && !backedUp)) invalid()

            val event = CameraEvent(
                cameraId = cameraId,
                id = id,
                kind = EventKind.SYSTEM,
                title = "Recording",
                description = "",
                timestamp = start,
                hasSnapshot = false,
                clipState = state,
                clipId = id,
                clipStart = start,
                clipBackedUp = backedUp,
                driveFileId = driveId
            )
            return RecordingEntry(event, seconds, bytes, recovered, privateLocal)
        }

        private fun invalid(): Nothing = throw IOException("Invalid recordings data")
    }
}

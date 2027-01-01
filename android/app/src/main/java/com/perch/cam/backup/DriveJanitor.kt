package com.perch.cam.backup

/** A clip that Perch uploaded. Several camera phones can share one Drive account. */
data class DriveClip(
    val id: String,
    val sizeBytes: Long,
    val createdMs: Long,
    /** False for uploads from before Perch had clean-up. Their owner never agreed to it, so they stay. */
    val mayDelete: Boolean = true,
    val version: Long? = null
)

/** Pure rule for which Drive clips to delete. The limits cover all cameras on the account together. */
object DriveJanitor {
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val BYTES_PER_GB = 1024L * 1024L * 1024L

    fun fits(bytes: Long, maxGb: Int) = bytes > 0 && (maxGb == 0 || bytes <= maxGb * BYTES_PER_GB)

    /** A storage error alone grants no permission to remove clips. */
    fun quotaPlan(clips: List<DriveClip>, nowMs: Long, keepDays: Int, maxGb: Int,
                  payload: Long, used: Long, total: Long): List<DriveClip> {
        if (!fits(payload, maxGb) || used < 0 || total < payload) return emptyList()
        val shortage = used - (total - payload)
        if (shortage <= 0) return emptyList()
        return planForFullDrive(plan(clips, nowMs, keepDays, maxGb, payload), shortage)
    }

    /** [keepDays] and [maxGb] of 0 mean "no limit". [needBytes] is room for the next upload. */
    fun plan(clips: List<DriveClip>, nowMs: Long, keepDays: Int, maxGb: Int, needBytes: Long = 0): List<DriveClip> {
        if (needBytes < 0 || needBytes > 0 && !fits(needBytes, maxGb)) return emptyList()
        val eligible = clips.filter { it.mayDelete }
        val oldestFirst = eligible.filter { it.createdMs <= nowMs - 3_600_000L }.sortedBy { it.createdMs }
        val doomed = LinkedHashSet<DriveClip>()
        if (keepDays > 0) oldestFirst.filterTo(doomed) { it.createdMs < nowMs - keepDays * DAY_MS }
        if (maxGb > 0) {
            var used = 0L
            for (clip in eligible) {
                if (clip in doomed) continue
                if (clip.sizeBytes <= 0 || clip.sizeBytes > Long.MAX_VALUE - used) return emptyList()
                used += clip.sizeBytes
            }
            for (clip in oldestFirst) {
                if (used <= maxGb * BYTES_PER_GB - needBytes) break
                if (doomed.add(clip)) used -= clip.sizeBytes
            }
        }
        return doomed.toList()
    }

    /** Drive itself is full: the oldest clips that together free [needBytes], or none if they cannot. */
    fun planForFullDrive(clips: List<DriveClip>, needBytes: Long): List<DriveClip> {
        val doomed = mutableListOf<DriveClip>()
        var remaining = needBytes
        for (clip in clips.filter { it.mayDelete }.sortedBy { it.createdMs }) {
            if (remaining <= 0) break
            if (clip.sizeBytes <= 0) continue
            doomed.add(clip)
            remaining -= clip.sizeBytes
        }
        return if (remaining <= 0) doomed else emptyList()
    }
}

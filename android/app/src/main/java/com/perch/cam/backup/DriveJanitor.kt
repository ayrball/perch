package com.perch.cam.backup

/** A clip that Perch uploaded. Several camera phones can share one Drive account. */
data class DriveClip(
    val id: String,
    val sizeBytes: Long,
    val createdMs: Long,
    /** False for uploads from before Perch had clean-up. Their owner never agreed to it, so they stay. */
    val mayDelete: Boolean = true
)

/** Pure rule for which Drive clips to delete. The limits cover all cameras on the account together. */
object DriveJanitor {
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val BYTES_PER_GB = 1024L * 1024L * 1024L

    /** [keepDays] and [maxGb] of 0 mean "no limit". [needBytes] is room for the next upload. */
    fun plan(clips: List<DriveClip>, nowMs: Long, keepDays: Int, maxGb: Int, needBytes: Long = 0): List<DriveClip> {
        val oldestFirst = clips.filter { it.mayDelete }.sortedBy { it.createdMs }
        val doomed = LinkedHashSet<DriveClip>()
        if (keepDays > 0) oldestFirst.filterTo(doomed) { it.createdMs < nowMs - keepDays * DAY_MS }
        if (maxGb > 0) {
            var used = oldestFirst.filter { it !in doomed }.sumOf { it.sizeBytes }
            for (clip in oldestFirst) {
                if (used + needBytes <= maxGb * BYTES_PER_GB) break
                if (doomed.add(clip)) used -= clip.sizeBytes
            }
        }
        return doomed.toList()
    }

    /** Drive itself is full: the oldest clips that together free [needBytes], or none if they cannot. */
    fun planForFullDrive(clips: List<DriveClip>, needBytes: Long): List<DriveClip> {
        val doomed = mutableListOf<DriveClip>()
        var freed = 0L
        for (clip in clips.filter { it.mayDelete }.sortedBy { it.createdMs }) {
            if (freed >= needBytes) break
            doomed.add(clip)
            freed += clip.sizeBytes
        }
        return if (freed >= needBytes) doomed else emptyList()
    }
}

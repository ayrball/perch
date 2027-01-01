package com.perch.cam.storage

import com.perch.cam.data.VideoQuality

/** Free space needed before starting a recording segment. */
object StorageBudget {
    private const val MB = 1024L * 1024L
    const val FLOOR_BYTES = 1024L * MB
    private const val OS_HEADROOM_BYTES = 512L * MB

    data class SegmentPlan(val quality: VideoQuality, val segmentMinutes: Int) {
        val durationSeconds = quality.maxSegmentSeconds(segmentMinutes)
        val requiredFreeBytes = StorageBudget.requiredFreeBytes(quality, segmentMinutes)
    }

    /** Keep the requested duration cap after fallback, but budget at the bound encoder rate. */
    fun segmentPlan(requested: VideoQuality, bound: VideoQuality, minutes: Int): SegmentPlan {
        val seconds = minOf(requested.maxSegmentSeconds(minutes), bound.maxSegmentSeconds(minutes))
        return SegmentPlan(bound, (seconds / 60L).toInt())
    }

    fun requiredFreeBytes(quality: VideoQuality, segmentMinutes: Int): Long {
        val segment = quality.bytesPerSegment(segmentMinutes)
        // 25 % slack for audio and encoder overshoot, plus room for the OS and other apps.
        return maxOf(FLOOR_BYTES, segment + segment / 4 + OS_HEADROOM_BYTES)
    }
}

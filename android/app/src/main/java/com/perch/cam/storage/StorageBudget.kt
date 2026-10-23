package com.perch.cam.storage

import com.perch.cam.data.VideoQuality

/**
 * How much free space must exist before a new segment may start. A flat margin is wrong both
 * ways: 1 GB is plenty for a 1-minute 720p segment but not for a 30-minute 4K one (~4.5 GB), and
 * a segment that runs out of space mid-way is lost.
 */
object StorageBudget {
    private const val MB = 1024L * 1024L
    const val FLOOR_BYTES = 1024L * MB
    private const val OS_HEADROOM_BYTES = 512L * MB

    fun requiredFreeBytes(quality: VideoQuality, segmentMinutes: Int): Long {
        val segment = quality.bytesPerSegment(segmentMinutes)
        // 25 % slack for audio and encoder overshoot, plus room for the OS and other apps.
        return maxOf(FLOOR_BYTES, segment + segment / 4 + OS_HEADROOM_BYTES)
    }
}

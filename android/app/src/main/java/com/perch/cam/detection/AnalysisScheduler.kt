package com.perch.cam.detection

/**
 * Decides which analysis steps run on a given camera frame, so a phone watching an empty room
 * all night does not do full-rate work.
 *
 * - Motion detection needs a handful of samples per second, not every camera frame.
 * - Object detection (by far the most expensive step) runs at full rate only while there
 *   is activity: motion or a person in the last few seconds. Otherwise it drops to a slow scan so a
 *   person who walks in and stands still is still found.
 * - When motion detection is turned off nothing tells when to look, so it looks twice a second until
 *   it finds a person.
 *
 * Not thread-safe; call from the single analysis thread.
 */
class AnalysisScheduler(
    private val motionIntervalMs: Long = 125,
    private val motionIntervalHotMs: Long = 333,
    private val scanActiveIntervalMs: Long = 200,
    private val scanActiveIntervalHotMs: Long = 1_000,
    private val scanBlindIntervalMs: Long = 500,
    private val scanIdleIntervalMs: Long = 2_000,
    private val scanIdleIntervalHotMs: Long = 4_000,
    private val activityWindowMs: Long = 5_000
) {
    private var lastMotionCheckMs = Long.MIN_VALUE / 2
    private var lastScanMs = Long.MIN_VALUE / 2
    private var lastMotionSeenMs = Long.MIN_VALUE / 2
    private var lastPersonMs = Long.MIN_VALUE / 2

    fun shouldCheckMotion(nowMs: Long, hot: Boolean): Boolean {
        val interval = if (hot) motionIntervalHotMs else motionIntervalMs
        if (nowMs - lastMotionCheckMs < interval) return false
        lastMotionCheckMs = nowMs
        return true
    }

    fun shouldScan(nowMs: Long, hot: Boolean, motionDetectionOn: Boolean): Boolean {
        val active = isActive(nowMs)
        val interval = when {
            active && hot -> scanActiveIntervalHotMs
            active -> scanActiveIntervalMs
            !motionDetectionOn -> if (hot) scanActiveIntervalHotMs else scanBlindIntervalMs
            hot -> scanIdleIntervalHotMs
            else -> scanIdleIntervalMs
        }
        if (nowMs - lastScanMs < interval) return false
        lastScanMs = nowMs
        return true
    }

    fun onMotionResult(nowMs: Long, motion: Boolean) {
        if (motion) lastMotionSeenMs = nowMs
    }

    fun onPeople(nowMs: Long, count: Int) {
        if (count > 0) lastPersonMs = nowMs
    }

    /** Something happened recently: motion or a person within the activity window. */
    fun isActive(nowMs: Long): Boolean =
        nowMs - lastMotionSeenMs < activityWindowMs || nowMs - lastPersonMs < activityWindowMs
}

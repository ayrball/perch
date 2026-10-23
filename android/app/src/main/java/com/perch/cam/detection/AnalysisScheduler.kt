package com.perch.cam.detection

/**
 * Decides which analysis steps run on a given camera frame, so a phone watching an empty room
 * all night does not do full-rate work.
 *
 * - Motion detection needs a handful of samples per second, not every camera frame.
 * - Face detection (ML Kit, by far the most expensive step) runs at full rate only while there
 *   is activity: motion or a face in the last few seconds. Otherwise it drops to a slow scan so a
 *   person who walks in and stands still is still found.
 * - When motion detection is turned off there is nothing to gate on, so faces scan normally.
 *
 * Not thread-safe; call from the single analysis thread.
 */
class AnalysisScheduler(
    private val motionIntervalMs: Long = 125,
    private val motionIntervalHotMs: Long = 333,
    private val faceActiveIntervalMs: Long = 200,
    private val faceActiveIntervalHotMs: Long = 1_000,
    private val faceIdleIntervalMs: Long = 2_000,
    private val faceIdleIntervalHotMs: Long = 4_000,
    private val activityWindowMs: Long = 5_000
) {
    private var lastMotionCheckMs = Long.MIN_VALUE / 2
    private var lastFaceScanMs = Long.MIN_VALUE / 2
    private var lastMotionSeenMs = Long.MIN_VALUE / 2
    private var lastFaceSeenMs = Long.MIN_VALUE / 2

    fun shouldCheckMotion(nowMs: Long, hot: Boolean): Boolean {
        val interval = if (hot) motionIntervalHotMs else motionIntervalMs
        if (nowMs - lastMotionCheckMs < interval) return false
        lastMotionCheckMs = nowMs
        return true
    }

    fun shouldScanFaces(nowMs: Long, hot: Boolean, motionDetectionOn: Boolean): Boolean {
        val active = !motionDetectionOn || isActive(nowMs)
        val interval = when {
            active && hot -> faceActiveIntervalHotMs
            active -> faceActiveIntervalMs
            hot -> faceIdleIntervalHotMs
            else -> faceIdleIntervalMs
        }
        if (nowMs - lastFaceScanMs < interval) return false
        lastFaceScanMs = nowMs
        return true
    }

    fun onMotionResult(nowMs: Long, motion: Boolean) {
        if (motion) lastMotionSeenMs = nowMs
    }

    fun onFaceResult(nowMs: Long, faceCount: Int) {
        if (faceCount > 0) lastFaceSeenMs = nowMs
    }

    /** Something happened recently: motion or a face within the activity window. */
    fun isActive(nowMs: Long): Boolean =
        nowMs - lastMotionSeenMs < activityWindowMs || nowMs - lastFaceSeenMs < activityWindowMs
}

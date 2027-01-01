package com.perch.cam.camera

/** All times except sensor timestamps and recorded durations use elapsed realtime in milliseconds.
 * The analyzer shares this tracker with the main thread. No camera calls run under its lock.
 */
internal class CameraProgress {
    private var bindId = 0L
    private var closedSinceMs = 0L
    private var recordingMs = 0L
    private var durationNs = 0L
    private var lastDurationAdvanceMs = -1L
    private var recordingHealthySinceMs = -1L
    private var nextCameraRepairMs = 0L
    private var cameraRetryMs = FIRST_CAMERA_RETRY_MS
    private var repairingClosedCamera = false
    private var rolloverFailing = false
    private var frameMs = 0L
    private var frameTimestampNs = Long.MIN_VALUE
    private var healthySinceMs = -1L
    private var nextFrameRepairMs = 0L
    private var frameRetryMs = FIRST_RETRY_MS

    @Synchronized
    fun onBind(nowMs: Long): Long {
        bindId++
        closedSinceMs = nowMs
        onRecordingStart(nowMs)
        resetHealth(nowMs)
        return bindId
    }

    @Synchronized
    fun onCameraClosed(nowMs: Long) {
        closedSinceMs = nowMs
    }

    @Synchronized
    fun onCameraOpen(nowMs: Long) {
        // A reopen can resume the same segment. Keep its duration high-water mark.
        recordingMs = nowMs
        resetHealth(nowMs)
    }

    private fun resetHealth(nowMs: Long) {
        recordingHealthySinceMs = -1L
        frameMs = nowMs
        frameTimestampNs = Long.MIN_VALUE
        healthySinceMs = -1L
    }

    @Synchronized
    fun onFrame(bindId: Long, timestampNs: Long, nowMs: Long) {
        if (bindId != this.bindId || timestampNs <= frameTimestampNs) return
        if (healthySinceMs < 0 || nowMs - frameMs > STALL_MS) healthySinceMs = nowMs
        frameTimestampNs = timestampNs
        frameMs = nowMs
        if (nowMs - healthySinceMs >= HEALTHY_MS) {
            if (nextFrameRepairMs != 0L) {
                nextFrameRepairMs = 0L
                frameRetryMs = FIRST_RETRY_MS
            }
            // Preview proves a paused camera reopened, but cannot clear a failing recorder's delay.
            if (repairingClosedCamera && !rolloverFailing) resetCameraRetry()
        }
    }

    @Synchronized
    fun onRecordingStart(nowMs: Long) {
        rolloverFailing = false
        durationNs = 0L
        recordingMs = nowMs
    }

    @Synchronized
    fun onRecordingEnd() {
        rolloverFailing = false
    }

    @Synchronized
    fun onStatus(recordedDurationNanos: Long, nowMs: Long, rolloverFailed: Boolean = false) {
        rolloverFailing = rolloverFailed
        // Time can advance in a file that won't close. Don't let it clear the repair delay.
        if (rolloverFailed) recordingHealthySinceMs = -1L
        if (recordedDurationNanos <= durationNs) return
        durationNs = recordedDurationNanos
        recordingMs = nowMs
        if (rolloverFailed) return
        // Segment boundaries grant startup grace but do not count as duration progress.
        if (recordingHealthySinceMs < 0 || nowMs - lastDurationAdvanceMs > STALL_MS) {
            recordingHealthySinceMs = nowMs
        }
        lastDurationAdvanceMs = nowMs
        if (nextCameraRepairMs != 0L && nowMs - recordingHealthySinceMs >= HEALTHY_MS) {
            resetCameraRetry()
        }
    }

    private fun resetCameraRetry() {
        nextCameraRepairMs = 0L
        cameraRetryMs = FIRST_CAMERA_RETRY_MS
        repairingClosedCamera = false
    }

    @Synchronized
    fun recordingOverdue(nowMs: Long): Boolean = nowMs - recordingMs > STALL_MS

    @Synchronized
    fun restartReason(
        nowMs: Long,
        cameraOpen: Boolean,
        recordingExpected: Boolean,
        storageWait: Boolean,
        cameraRetrying: Boolean = false,
        rolloverFailedSinceMs: Long? = null
    ): String? {
        if (!cameraOpen) {
            val limit = if (cameraRetrying) BUSY_MS else STALL_MS
            return if (nowMs >= nextCameraRepairMs && nowMs - closedSinceMs > limit) "camera_closed" else null
        }
        // One rebind repairs both streams. Do not alternate reasons to bypass the delay.
        val rolloverOverdue = rolloverFailedSinceMs != null && nowMs - rolloverFailedSinceMs > STALL_MS
        if (recordingExpected && !storageWait && (recordingOverdue(nowMs) || rolloverOverdue)) {
            return if (nowMs >= nextCameraRepairMs) "recording_stalled" else null
        }
        if (nowMs - frameMs > STALL_MS && nowMs >= nextFrameRepairMs) return "frames_stalled"
        return null
    }

    @Synchronized
    fun onAutoRestart(reason: String, nowMs: Long) {
        when (reason) {
            "frames_stalled" -> {
                nextFrameRepairMs = nowMs + frameRetryMs
                frameRetryMs = minOf(frameRetryMs * 2, MAX_RETRY_MS)
                healthySinceMs = -1L
            }
            "camera_closed", "recording_stalled" -> {
                nextCameraRepairMs = nowMs + cameraRetryMs
                cameraRetryMs = minOf(cameraRetryMs * 2, MAX_CAMERA_RETRY_MS)
                repairingClosedCamera = reason == "camera_closed"
                recordingHealthySinceMs = -1L
                healthySinceMs = -1L
            }
        }
    }

    private companion object {
        const val STALL_MS = 15_000L
        const val BUSY_MS = 120_000L
        const val HEALTHY_MS = 60_000L
        const val FIRST_CAMERA_RETRY_MS = 30_000L
        const val MAX_CAMERA_RETRY_MS = 120_000L
        const val FIRST_RETRY_MS = 60_000L
        const val MAX_RETRY_MS = 900_000L
    }
}

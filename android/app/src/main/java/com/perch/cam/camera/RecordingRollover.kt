package com.perch.cam.camera

/** One file, on the main thread. Only Status can request a rollover. No delayed stop owns a handle. */
internal class RecordingRollover(
    private val lifetime: CameraLifetime,
    private val ownsRecording: () -> Boolean,
    private val evaluate: (Long, ClipPolicy.StopRequest?) -> ClipPolicy.StopRequest?,
    private val onFirstFailure: () -> Unit
) {
    private var stopping = false
    private var failures = 0
    private var nextAttemptMs = 0L
    private var failure: ClipPolicy.StopRequest? = null
    val failing: Boolean get() = failure != null

    private fun current(): Boolean = !lifetime.released && lifetime.recordingRequested &&
        !lifetime.rebindPending && ownsRecording()

    fun acceptsProgress(): Boolean = !stopping && current()

    /** False for a stale event or a file already waiting for Finalize. Times use elapsed realtime. */
    fun onStatus(nowMs: Long, stop: () -> Unit): Boolean {
        if (!acceptsProgress()) return false
        // New activity can change the deadline without replenishing this file's attempts or logs.
        failure = evaluate(nowMs, failure)
        if (!failing || failures > RETRY_DELAYS_MS.size || nowMs < nextAttemptMs) return true
        stopping = true
        try {
            stop()
            failure = null
        } catch (_: Exception) {
            stopping = false
            if (failures < RETRY_DELAYS_MS.size) nextAttemptMs = nowMs + RETRY_DELAYS_MS[failures]
            failures++
            if (failures == 1) onFirstFailure()
        }
        // A stop that finished the file must not credit this Status to its replacement.
        return current()
    }

    /** Settings changes and watchdog checks only re-evaluate an existing failure. */
    fun failureSince(nowMs: Long): Long? {
        if (!failing || !acceptsProgress()) return null
        failure = evaluate(nowMs, failure)
        return failure?.sinceMs
    }

    private companion object {
        val RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L)
    }
}

package com.perch.cam.service

import android.content.Context

/** Pure downtime calculation, unit-tested separately from SharedPreferences. */
object DowntimePolicy {
    /** Gaps shorter than this are normal (the heartbeat runs once a minute). */
    const val THRESHOLD_MS = 3 * 60_000L

    /**
     * How long the camera was not running before this start, or null if that was expected: first
     * run ever, the user pressed Stop, or the gap is within normal heartbeat jitter.
     */
    fun downtimeMs(lastBeatMs: Long, stoppedCleanly: Boolean, nowMs: Long, thresholdMs: Long = THRESHOLD_MS): Long? {
        if (lastBeatMs <= 0L || stoppedCleanly) return null
        val gap = nowMs - lastBeatMs
        return gap.takeIf { it >= thresholdMs }
    }
}

/**
 * Remembers when the service was last alive. If it starts again after an unexpected gap (crash,
 * kill, battery died, reboot), the owner gets a "camera was offline" alert instead of silently
 * missing footage.
 */
class Heartbeat(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("perch_runtime", Context.MODE_PRIVATE)

    val wasStoppedByOwner: Boolean get() = prefs.getBoolean(KEY_CLEAN_STOP, false)

    /** Call when monitoring starts. Returns the unexpected downtime that just ended, if any. */
    fun onServiceStarted(nowMs: Long = System.currentTimeMillis()): Long? {
        val downtime = DowntimePolicy.downtimeMs(
            lastBeatMs = prefs.getLong(KEY_LAST_BEAT, 0L),
            stoppedCleanly = prefs.getBoolean(KEY_CLEAN_STOP, false),
            nowMs = nowMs
        )
        prefs.edit().putLong(KEY_LAST_BEAT, nowMs).putBoolean(KEY_CLEAN_STOP, false).apply()
        return downtime
    }

    fun beat(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_LAST_BEAT, nowMs).apply()
    }

    /** The user stopped monitoring on purpose: the next start is not a downtime. */
    fun markCleanStop(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_LAST_BEAT, nowMs).putBoolean(KEY_CLEAN_STOP, true).apply()
    }

    private companion object {
        const val KEY_LAST_BEAT = "last_heartbeat"
        const val KEY_CLEAN_STOP = "clean_stop"
    }
}

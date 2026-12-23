package com.perch.cam.camera

import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode

/** One recording file and what happened in it. Each file has its own, so late events never mix. */
class Segment<F>(val file: F, val startedAtMs: Long) {
    @Volatile var hadMotion = false
        private set
    @Volatile var hadPerson = false
        private set
    @Volatile var firstActivityMs: Long? = null
        private set
    @Volatile var lastActivityMs: Long? = null
        private set
    @Volatile var durationSeconds = 0L

    val hadActivity: Boolean get() = lastActivityMs != null

    fun onMotion(nowMs: Long) { hadMotion = true; touch(nowMs) }
    fun onPerson(nowMs: Long) { hadPerson = true; touch(nowMs) }

    private fun touch(nowMs: Long) {
        if (firstActivityMs == null) firstActivityMs = nowMs
        lastActivityMs = nowMs
    }
}

/**
 * Decides when a file ends and which files are kept.
 *
 * The camera cannot start a file in the past, so "motion clips" are made by recording all the time
 * in short files: a quiet file is thrown away, and a file with activity goes on until it is quiet.
 */
object ClipPolicy {
    const val IDLE_SECONDS = 30L
    const val QUIET_MS = 10_000L
    /** Activity this soon after a file starts means the previous file shows the beginning. */
    const val PREROLL_MS = 5_000L
    /** Files further apart than this do not show one event. */
    const val MAX_GAP_MS = 10_000L

    /** Without any detector there is nothing to trigger a clip, so everything is kept. */
    fun effectiveMode(s: PerchSettings): RecordMode =
        if (s.motionDetectionEnabled || s.objectDetectionEnabled) s.recordMode else RecordMode.CONTINUOUS

    fun shouldRollOver(mode: RecordMode, segment: Segment<*>, seconds: Long, maxSeconds: Long, nowMs: Long): Boolean {
        if (seconds >= maxSeconds) return true
        if (mode == RecordMode.CONTINUOUS) return false
        val last = segment.lastActivityMs ?: return seconds >= IDLE_SECONDS
        return nowMs - last >= QUIET_MS
    }
}

/** Holds the last quiet file until the next one shows whether it is needed. Main thread only. */
class IdleHold<F> {
    data class Decision<F>(val save: List<Segment<F>>, val discard: List<Segment<F>>)

    private var held: Segment<F>? = null

    fun onFinished(segment: Segment<F>, mode: RecordMode): Decision<F> {
        val previous = held
        held = null
        val save = mutableListOf<Segment<F>>()
        val discard = mutableListOf<Segment<F>>()
        if (previous != null) {
            val first = segment.firstActivityMs
            val showsTheStart = first != null && first - segment.startedAtMs <= ClipPolicy.PREROLL_MS
            val follows = segment.startedAtMs - (previous.startedAtMs + previous.durationSeconds * 1000) <= ClipPolicy.MAX_GAP_MS
            (if (follows && (showsTheStart || mode == RecordMode.CONTINUOUS)) save else discard).add(previous)
        }
        if (segment.hadActivity || mode == RecordMode.CONTINUOUS) save.add(segment) else held = segment
        return Decision(save, discard)
    }

    /** Recording stopped: no next file will ask for the held one. */
    fun flush(): Segment<F>? = held.also { held = null }
}

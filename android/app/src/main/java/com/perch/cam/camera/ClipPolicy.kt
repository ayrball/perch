package com.perch.cam.camera

import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.UploadStatus

/** One recording file and what happened in it. Each file has its own, so late events never mix. */
class Segment<F>(val file: F, val startedAtMs: Long, val startedElapsedMs: Long) {
    @Volatile var hadMotion = false
        private set
    @Volatile var hadPerson = false
        private set
    // Activity times use elapsed realtime. Only startedAtMs uses wall time.
    @Volatile var firstActivityMs: Long? = null
        private set
    @Volatile var lastActivityMs: Long? = null
        private set
    @Volatile var durationMs = 0L
        private set
    val durationSeconds: Long get() = durationMs / 1000L

    // CameraX can report zero at Finalize after reporting progress.
    fun noteDuration(recordedNanos: Long): Long {
        durationMs = maxOf(durationMs, recordedNanos / 1_000_000L)
        return durationSeconds
    }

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

    fun shouldRollOver(
        startMode: RecordMode,
        currentMode: RecordMode,
        segment: Segment<*>,
        seconds: Long,
        maxSeconds: Long,
        nowMs: Long
    ): Boolean = stopRequest(startMode, currentMode, segment, seconds, maxSeconds, nowMs, null) != null

    internal data class StopRequest(val sinceMs: Long, val activityCanCancel: Boolean, val lastActivityMs: Long?)

    /** Track continuous eligibility across changes between idle, quiet, mode and duration stops. */
    internal fun stopRequest(
        startMode: RecordMode,
        currentMode: RecordMode,
        segment: Segment<*>,
        seconds: Long,
        maxSeconds: Long,
        nowMs: Long,
        previous: StopRequest?
    ): StopRequest? {
        val required = startMode != currentMode || seconds >= maxSeconds
        val last = segment.lastActivityMs
        val quietSince = last?.plus(QUIET_MS)
        if (!required) {
            if (startMode == RecordMode.CONTINUOUS) return null
            if (quietSince == null && seconds < IDLE_SECONDS) return null
            if (quietSince != null && nowMs < quietSince) return null
        }

        // Only the previous reason tells us whether intervening activity broke the interval.
        // A new mode or duration stop counts from observation, or from quiet if that came first.
        val since = when {
            previous == null -> nowMs
            previous.activityCanCancel && last != previous.lastActivityMs && quietSince != null ->
                minOf(nowMs, quietSince)
            else -> previous.sinceMs
        }
        return StopRequest(since, !required, last)
    }
}

/** Holds the last quiet file until the next one shows whether it is needed. Main thread only. */
class IdleHold<F> {
    data class Decision<F>(
        val save: List<Segment<F>>,
        val discard: List<Segment<F>>,
        val privateLocal: Segment<F>? = null
    ) {
        internal fun applyToFiles(
            save: (Segment<F>, UploadStatus) -> Unit,
            discard: (F) -> Unit
        ) {
            // A confirmed save, including pre-motion footage, always follows normal backup rules.
            this.save.forEach { save(it, UploadStatus.PENDING) }
            privateLocal?.let { save(it, UploadStatus.PRIVATE_LOCAL) }
            this.discard.forEach { discard(it.file) }
        }
    }

    private var held: Segment<F>? = null
    private var latestFinishedStartMs = -1L
    private var stopped = false

    /** Retire this session before a new start. Its last file can still need the held lead-in. */
    fun stop(awaitingFinalFile: Boolean): Segment<F>? {
        stopped = true
        return if (awaitingFinalFile) null else flush()
    }

    fun onFinished(segment: Segment<F>, startMode: RecordMode, forceKeep: Boolean = false): Decision<F> {
        val keep = segment.hadActivity || startMode == RecordMode.CONTINUOUS
        if (segment.startedElapsedMs < latestFinishedStartMs) {
            return when {
                keep -> Decision(listOf(segment), emptyList())
                forceKeep -> Decision(emptyList(), emptyList(), segment)
                else -> Decision(emptyList(), listOf(segment))
            }
        }
        latestFinishedStartMs = segment.startedElapsedMs
        val previous = held
        held = null
        val save = mutableListOf<Segment<F>>()
        val discard = mutableListOf<Segment<F>>()
        if (previous != null) {
            val first = segment.firstActivityMs
            val showsTheStart = first != null && first - segment.startedElapsedMs in 0L..ClipPolicy.PREROLL_MS
            val gap = segment.startedElapsedMs - previous.startedElapsedMs - previous.durationMs
            val follows = gap in 0L..ClipPolicy.MAX_GAP_MS
            // Starting continuous recording alone cannot authorize saving earlier quiet footage.
            (if (follows && showsTheStart) save else discard).add(previous)
        }
        when {
            keep -> save.add(segment)
            // A failed rebind stop can finish in a live session. Never offer it as shared pre-motion.
            forceKeep -> return Decision(save, discard, privateLocal = segment)
            stopped -> discard.add(segment)
            else -> held = segment
        }
        return Decision(save, discard)
    }

    /** Recording stopped: no next file will ask for the held one. */
    fun flush(): Segment<F>? = held.also { held = null }
}

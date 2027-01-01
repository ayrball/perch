package com.perch.cam.camera

import com.perch.cam.data.RecordMode
import com.perch.cam.detection.SoundTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executor

/** Serialize file ownership, activity writes and their recording indicators with pause. */
internal class RecordingActivity<F>(
    private val state: MutableStateFlow<CameraEngineState>,
    private val elapsedMs: () -> Long
) {
    // Pending detection belongs to an uninterrupted session, even when CameraX changes files.
    class Session {
        var personConfirmed = false
        var pendingMotion = false
        var pendingPerson = false
    }

    private var binding = 0L
    var session: Session? = null
        private set
    @Volatile var current: Segment<F>? = null
        private set
    private var draining: Segment<F>? = null

    @Synchronized
    fun start(segment: Segment<F>, mode: RecordMode) {
        val owner = session ?: Session().also { session = it }
        draining = null
        current = segment
        // A result can arrive after Finalize but before the next start returns its handle.
        if (owner.pendingMotion) segment.onMotion(elapsedMs())
        if (owner.pendingPerson) segment.onPerson(elapsedMs())
        owner.pendingMotion = false
        owner.pendingPerson = false
        state.update { it.copy(isSavingClip = mode == RecordMode.CONTINUOUS || segment.hadActivity) }
    }

    @Synchronized
    fun stop(drain: Boolean = false) {
        draining = if (drain) current else null
        if (draining == null) session = null
        clearCurrent()
    }

    @Synchronized
    fun rollover() {
        // Freeze the old file before IdleHold decides whether to hold it for pre-roll.
        clearCurrent()
    }

    private fun clearCurrent() {
        current = null
        state.update {
            it.copy(isRecording = false, isSavingClip = false, isRecordingAudio = false, currentRecordingSeconds = 0L)
        }
    }

    @Synchronized
    fun onRebind() {
        binding++
        stop()
    }

    // CameraX can enqueue a frame well before analysis runs. Even a late submission from
    // the previous camera must not acquire the new camera's recording session.
    var frameSession: Session? = null
        private set // Single analysis thread only.

    fun analyzerExecutor(worker: Executor): Executor {
        val owner = binding
        return Executor { task ->
            val source = synchronized(this) { if (owner == binding) session else null }
            worker.execute {
                frameSession = source
                try {
                    task.run()
                } finally {
                    frameSession = null
                }
            }
        }
    }

    /** Bind each sample to the session or recording wait at the first microphone read. */
    @Synchronized
    fun captureEventClip(lifetime: CameraLifetime): (() -> SoundTarget)? {
        if (draining != null || lifetime.released || !lifetime.recordingRequested) return null
        val source = session ?: return lifetime.captureSoundWait()
        return {
            synchronized(this) {
                if (lifetime.released || !lifetime.recordingRequested || source !== session || draining != null) {
                    SoundTarget.STALE
                } else {
                    // Keep the session check, pending mark and alert decision on the same side of rollover.
                    mark(source)
                    if (current == null) SoundTarget.GAP else SoundTarget.CLIP
                }
            }
        }
    }

    fun onMotion(source: Session?) = mark(source)

    fun onPerson(source: Session?, seenNow: Boolean) = mark(source, person = true, seenNow = seenNow)

    @Synchronized
    private fun mark(source: Session?, person: Boolean = false, seenNow: Boolean = true) {
        if (source == null || source !== session) return
        // Only a sighting in this session can authorize a retained track.
        if (person && !seenNow && !source.personConfirmed) return
        if (person) source.personConfirmed = true
        val target = current ?: draining
        if (target == null) {
            // Only an ordinary rollover keeps a session open between files.
            if (person) source.pendingPerson = true else source.pendingMotion = true
            return
        }
        if (person) target.onPerson(elapsedMs()) else target.onMotion(elapsedMs())
        if (target === current && !state.value.isSavingClip) state.update { it.copy(isSavingClip = true) }
    }
}

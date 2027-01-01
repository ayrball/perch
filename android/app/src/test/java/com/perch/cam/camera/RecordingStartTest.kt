package com.perch.cam.camera

import com.perch.cam.util.RestartBackoff
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class RecordingStartTest {
    private val delays = mutableListOf<Long>()
    private val tasks = mutableListOf<() -> Unit>()
    private val warnings = mutableListOf<String>()
    private var cancelled = 0
    private val life = CameraLifetime { delay, task ->
        delays.add(delay)
        tasks.add(task)
        val cancel: () -> Unit = { cancelled++ }
        cancel
    }.apply { resume() }
    private val guard = RecordingStart(life, RestartBackoff()) { warnings.add(it) }
    private var session = Any()
    private var active: Int? = null
    private var preparations = 0
    private var binds = 0
    private val starts = mutableListOf<Pair<Int, Boolean>>()
    private var prepare: () -> Int = { ++preparations }
    private var audio: (Int) -> Int? = { it }
    private var start: (Int, Boolean) -> Int = { pending, sound ->
        starts.add(pending to sound)
        pending
    }
    private var rebind: () -> Unit = { binds++ }

    private fun record() {
        val owner = session
        val handle = guard.attempt(
            ownsAttempt = { session === owner && active == null },
            prepare = prepare,
            enableAudio = audio,
            start = start,
            rebind = rebind,
            retry = ::record
        )
        if (handle != null) active = handle
    }

    @Test fun prepareThenStartFailBeforeRetrySucceeds() {
        prepare = {
            if (++preparations == 1) error("private path")
            preparations
        }
        start = { pending, _ ->
            if (pending == 2) throw SecurityException("private path")
            pending
        }
        record()
        record()
        assertEquals(1, preparations)
        assertNull(active)
        tasks.single().invoke()
        assertNull(active)
        assertEquals(listOf(1000L, 2000L), delays)
        tasks.last().invoke()
        assertEquals(3, active)
        assertFalse(life.retryPending)
        assertEquals(2, warnings.size)
        assertFalse(warnings.any { "private path" in it })
    }

    @Test fun failedAudioUsesFreshVideoOnlyRequestAndNextSegmentTriesAudio() {
        audio = { if (it == 1) throw SecurityException("private path") else it }
        record()
        assertEquals(2, active)
        active = null
        record()
        assertEquals(listOf(2 to false, 3 to true), starts)
        assertFalse(warnings.single().contains("private path"))
        assertTrue(tasks.isEmpty())
    }

    @Test fun failedFallbackWaitsInsteadOfTryingAgainInline() {
        audio = { error("audio") }
        prepare = {
            if (++preparations == 2) error("fallback")
            preparations
        }
        record()
        assertNull(active)
        assertEquals(2, preparations)
        assertEquals(listOf(1000L), delays)
        tasks.single().invoke()
        assertEquals(listOf(4 to false), starts)
    }

    @Test fun persistentFailureCapsDelayAndRebindsOnlyOnDelayedRetries() {
        start = { _, _ -> error("start") }
        record()
        repeat(7) { tasks[it].invoke() }
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 30000L), delays)
        assertEquals(2, binds)
        assertNull(active)
    }

    @Test fun staleFailureCannotClearOrRetryOverAnotherRecording() {
        start = { _, _ ->
            active = 42
            error("old start")
        }
        record()
        assertEquals(42, active)
        assertTrue(tasks.isEmpty())
    }

    @Test fun lateFinalizeAfterFailedResumeCannotRestartOrRebind() {
        record()
        val stoppedSession = session
        assertEquals(1, active)
        life.pause()
        active = null
        session = Any()
        life.resume()
        start = { _, _ -> error("resume failed") }
        record()
        assertTrue(life.retryPending)

        assertFalse(guard.canRestartAfterFinalize({ session === stoppedSession }, rebind))
        assertEquals(0, binds)
        tasks.single().invoke()
        assertEquals(listOf(1000L, 2000L), delays)
    }

    @Test fun finalizeRechecksSessionAfterPendingRebind() {
        val owner = session
        assertTrue(guard.canRestartAfterFinalize({ session === owner }, rebind))
        assertFalse(guard.canRestartAfterFinalize({ session === owner }) { session = Any() })
    }

    @Test fun changedSessionDuringRebindStopsOldRetry() {
        start = { _, _ -> error("start") }
        rebind = { session = Any() }
        record()
        repeat(3) { tasks[it].invoke() }
        assertEquals(3, preparations)
        assertFalse(life.retryPending)
    }

    @Test fun pauseAndReleaseInvalidateEvenAlreadyQueuedRetries() {
        start = { _, _ -> error("start") }
        record()
        life.pause()
        life.resume()
        record()
        tasks.first().invoke()
        assertTrue(life.retryPending)
        life.release()
        tasks.last().invoke()
        assertFalse(life.retryPending)
        assertEquals(2, cancelled)
        assertEquals(2, preparations)
    }

    @Test fun cancellationEscapesAllThreeStagesWithoutFallbackOrRetry() {
        val cancellation = CancellationException("cancel")
        fun checkCancellation() {
            try {
                record()
                fail("Cancellation was swallowed")
            } catch (e: CancellationException) {
                assertSame(cancellation, e)
            }
        }
        start = { _, _ -> throw cancellation }
        checkCancellation()
        audio = { throw cancellation }
        checkCancellation()
        prepare = { throw cancellation }
        checkCancellation()
        assertEquals(2, preparations)
        assertTrue(tasks.isEmpty())
        assertTrue(warnings.isEmpty())
    }
}

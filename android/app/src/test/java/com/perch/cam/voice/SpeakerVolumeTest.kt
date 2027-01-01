package com.perch.cam.voice

import com.perch.cam.streaming.CallSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class SpeakerVolumeTest {
    private class FakeVolume : MediaVolume {
        var level = 3
        var max = 10
        var reads = 0
        var onRead: (Int) -> Unit = {}
        var readFailure: Throwable? = null
        var denyMaximum = false
        var denyWrite = false
        var ignoreWrite = false
        val writes = mutableListOf<Int>()

        override fun current(): Int {
            onRead(++reads)
            readFailure?.let { throw it }
            return level
        }

        override fun maximum(): Int = if (denyMaximum) error("Unavailable") else max

        override fun set(level: Int) {
            writes.add(level)
            if (denyWrite) throw SecurityException()
            if (!ignoreWrite) this.level = level
        }
    }

    private val audio = FakeVolume()
    private val volume = SpeakerVolume(audio) { 80 }

    @Test fun initialActiveCallSharesVolumeUntilLastUserLeaves() = runTest {
        val announcement = volume.raise()
        var stops = 0
        var updates = 0
        volume.followCalls(flow {
            emit(1L)
            announcement()
            assertEquals(8, audio.level)
            emit(null)
            assertEquals(3, audio.level)
        }, { stops++ }) { updates++ }
        assertEquals(1, stops)
        assertEquals(2, updates)
        assertEquals(listOf(8, 3), audio.writes)
    }

    @Test fun replacementWithoutObservedIdleInterruptsOldRequestAndKeepsOneVolumeUse() = runTest {
        val sessions = CallSessions()
        sessions.update(1)
        val first = Playback(sessions.id.value) { sessions.id.value }
        var starts = 0
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            volume.followCalls(sessions.id, {
                starts++
                first.interruptForCall()
            }) {}
        }
        assertFalse(first.finished.isCompleted)
        // Update twice before the collector resumes. The listener count is again one.
        sessions.update(0)
        sessions.update(1)
        yield()
        assertEquals(2, starts)
        assertTrue(first.finished.isCompleted)
        assertFalse(first.finished.await())
        assertEquals(listOf(8), audio.writes)
        sessions.update(0)
        yield()
        assertEquals(listOf(8, 3), audio.writes)
        observer.cancelAndJoin()
    }

    @Test fun overlappingListenersKeepExplicitPlaybackAndVolumeUntilLastExit() = runTest {
        val sessions = CallSessions()
        sessions.update(1)
        val request = Playback(sessions.id.value) { sessions.id.value }
        var starts = 0
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            volume.followCalls(sessions.id, {
                starts++
                request.interruptForCall()
            }) {}
        }
        sessions.update(2)
        yield()
        sessions.update(1)
        yield()
        assertEquals(1, starts)
        assertTrue(request.allowed())
        assertEquals(listOf(8), audio.writes)
        sessions.update(0)
        yield()
        assertEquals(listOf(8, 3), audio.writes)
        observer.cancelAndJoin()
    }

    @Test fun initialIdleDoesNotReleaseAnAnnouncement() = runTest {
        val release = volume.raise()
        volume.followCalls(flowOf(null), { error("Unexpected stop") }) { error("Unexpected update") }
        assertEquals(8, audio.level)
        release()
        assertEquals(3, audio.level)
    }

    @Test fun cancelledCallCollectorReleasesVolume() = runTest {
        try {
            volume.followCalls(flowOf(1L), {}) { throw CancellationException() }
            error("Cancellation lost")
        } catch (_: CancellationException) {
            assertEquals(3, audio.level)
        }
    }

    @Test fun resetRestoresOnceAndLateReleasesCannotEndNextSession() {
        val first = volume.raise()
        val second = volume.raise()
        volume.reset()
        volume.reset()
        audio.level = 5
        val next = volume.raise()
        first()
        second()
        assertEquals(8, audio.level)
        next()
        assertEquals(listOf(8, 3, 8, 5), audio.writes)
    }

    @Test fun manualChangeBecomesNextStartingLevel() {
        val release = volume.raise()
        audio.level = 6
        release()
        volume.raise().invoke()
        assertEquals(listOf(8, 8, 6), audio.writes)
    }

    @Test fun failedReadStillBalancesOverlapAndForgetsEarlierVolume() {
        volume.raise().invoke()
        audio.readFailure = SecurityException()
        val first = volume.raise()
        audio.readFailure = null
        audio.level = 4
        val second = volume.raise()
        first()
        second()
        assertEquals(listOf(8, 3), audio.writes)
        volume.raise().invoke()
        assertEquals(4, audio.level)
    }

    @Test fun unavailableMaximumInvalidRangeMuteAndUnchangedLevelSkipWrites() {
        audio.denyMaximum = true
        volume.raise().invoke()
        audio.denyMaximum = false
        for (max in listOf(-1, 0, 2)) {
            audio.max = max
            volume.raise().invoke()
        }
        audio.max = 10
        for (level in listOf(-1, 0, 8)) {
            audio.level = level
            volume.raise().invoke()
        }
        assertEquals(emptyList<Int>(), audio.writes)
    }

    @Test fun deniedOrIgnoredWriteNeverArmsRestore() {
        for (denied in listOf(true, false)) {
            audio.level = 3
            audio.denyWrite = denied
            audio.ignoreWrite = !denied
            val release = volume.raise()
            audio.level = 8
            audio.denyWrite = false
            audio.ignoreWrite = false
            release()
        }
        assertEquals(listOf(8, 8), audio.writes)
    }

    @Test fun failedRestoreIsNeverRetried() {
        volume.raise()
        audio.denyWrite = true
        volume.reset()
        audio.denyWrite = false
        volume.reset()
        audio.level = 4
        val release = volume.raise()
        audio.readFailure = SecurityException()
        release()
        audio.readFailure = null
        volume.reset()
        audio.level = 5
        volume.raise().invoke()
        assertEquals(listOf(8, 3, 8, 8, 5), audio.writes)
    }

    @Test fun cancellationAndErrorsEscapeWithoutLeakingUsers() {
        audio.readFailure = CancellationException()
        assertThrows(CancellationException::class.java) { volume.raise() }
        audio.readFailure = AssertionError()
        assertThrows(AssertionError::class.java) { volume.raise() }
        audio.readFailure = null
        volume.raise().invoke()
        assertEquals(listOf(8, 3), audio.writes)
    }

    @Test fun halfStepRoundsUpBeforeRestoring() {
        audio.max = 25
        val speaker = SpeakerVolume(audio) { 58 }
        speaker.raise().invoke()
        assertEquals(listOf(15, 3), audio.writes)
    }

    @Test fun transientConfirmationFailureRetriesOnceAndRestores() {
        audio.onRead = { if (it == 2) throw SecurityException() }
        volume.raise().invoke()
        assertEquals(4, audio.reads)
        assertEquals(listOf(8, 3), audio.writes)
    }

    @Test fun retryDoesNotClaimManualChange() {
        audio.onRead = {
            if (it == 2) throw SecurityException()
            if (it == 3) audio.level = 6
        }
        val release = volume.raise()
        assertEquals(3, audio.reads)
        assertEquals(6, audio.level)
        audio.level = 8
        release()
        assertEquals(listOf(8), audio.writes)
    }

    @Test fun persistentConfirmationFailureStopsAfterOneRetry() {
        audio.onRead = { if (it >= 2) error("Unavailable") }
        volume.raise().invoke()
        assertEquals(3, audio.reads)
        assertEquals(listOf(8), audio.writes)
    }
}

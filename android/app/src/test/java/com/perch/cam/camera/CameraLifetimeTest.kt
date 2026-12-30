package com.perch.cam.camera

import com.perch.cam.data.RecordMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraLifetimeTest {
    private val delays = mutableListOf<Long>()
    private val tasks = mutableListOf<() -> Unit>()
    private var cancelled = 0
    private var starts = 0
    private val life = CameraLifetime { delay, task ->
        delays.add(delay)
        tasks.add(task)
        val cancel: () -> Unit = { cancelled++ }
        cancel
    }

    private var binds = 0

    private fun manualRebind(bound: Boolean = true, active: Boolean = false) {
        life.rebindAndResumeIfRequested(
            rebind = {
                binds++
                bound
            },
            recordingActive = { active },
            start = { starts++ }
        )
    }

    @Test fun manualRebindWhilePausedRestoresOnlyPreview() {
        life.resume()
        life.pause()
        manualRebind()
        assertEquals(1, binds)
        assertEquals(0, starts)
    }

    @Test fun manualRebindRespectsRecordingRetryAndStorageWait() {
        life.resume()
        life.scheduleRetry(1000) { error("unexpected retry") }
        manualRebind()
        life.pause()
        life.resume()
        life.startStorage { { } }
        manualRebind()
        assertEquals(2, binds)
        assertEquals(0, starts)
    }

    @Test fun manualRebindDoesNotDuplicateActiveRecording() {
        life.resume()
        manualRebind(active = true)
        assertEquals(1, binds)
        assertEquals(0, starts)
    }

    @Test fun manualRebindStartsRecordingOnlyAfterSuccess() {
        life.resume()
        manualRebind(bound = false)
        assertEquals(0, starts)
        manualRebind()
        assertEquals(2, binds)
        assertEquals(1, starts)
    }

    @Test fun repeatedBindFailuresKeepOneDeadlinePerAttempt() {
        var attempts = 0
        fun failBind() {
            life.scheduleBindRetry {
                attempts++
                failBind()
            }
        }
        repeat(3) { round ->
            repeat(10) { failBind() }
            assertEquals(List(round + 1) { 5_000L }, delays)
            val retry = tasks.last()
            retry()
            retry() // A late duplicate cannot take the next attempt.
            assertEquals(round + 1, attempts)
        }
        assertEquals(4, tasks.size)
        assertEquals(0, cancelled)
    }

    @Test fun successfulBindCancelsOnlyTheOldRetry() {
        life.scheduleBindRetry { error("stale bind") }
        life.cancelBindRetry()
        assertEquals(1, cancelled)
        life.scheduleBindRetry { starts++ }
        tasks.first().invoke()
        assertEquals(0, starts)
        tasks.last().invoke()
        assertEquals(1, starts)
        assertEquals(listOf(5_000L, 5_000L), delays)
    }

    @Test fun pauseKeepsPreviewRecoveryAndCancelsRecordingRetry() {
        life.resume()
        var previews = 0
        life.scheduleBindRetry {
            previews++
            assertFalse(life.recordingRequested)
        }
        life.scheduleRetry(1000) { error("paused recording") }
        life.pause()
        assertEquals(1, cancelled)
        assertEquals(2, tasks.size)
        tasks.forEach { it() }
        assertEquals(1, previews)
    }

    @Test fun releaseCancelsBindRetryAndRejectsLaterFailures() {
        life.scheduleBindRetry { error("released camera") }
        life.release()
        life.scheduleBindRetry { error("new retry after release") }
        assertEquals(1, cancelled)
        tasks.single().invoke()
    }

    @Test fun pausedRetryCannotStealNextAttemptEvenIfItRunsLate() {
        life.resume()
        life.scheduleRetry(30_000) { starts++ }
        life.pause()
        assertFalse(life.retryPending)
        assertEquals(1, cancelled)
        life.resume()
        life.scheduleRetry(1000) { starts++ }
        tasks.first().invoke()
        assertEquals(0, starts)
        assertTrue(life.retryPending)
        tasks.last().invoke()
        assertEquals(1, starts)
        assertFalse(life.retryPending)
    }

    @Test fun onlyOneRetryOwnsTheDelayAndReleasesItBeforeCallback() {
        life.resume()
        life.scheduleRetry(30_000) {
            assertFalse(life.retryPending)
            starts++
            life.scheduleRetry(2000) { starts++ }
        }
        life.scheduleRetry(1) { error("unexpected second retry") }
        assertEquals(listOf(30_000L), delays)
        tasks.first().invoke()
        tasks.first().invoke()
        assertTrue(life.retryPending)
        tasks.last().invoke()
        assertEquals(2, starts)
        assertFalse(life.retryPending)
    }

    @Test fun releasePreventsRebindingOrResumingEvenAfterALateFinalize() {
        life.resume()
        life.requestRebind()
        life.scheduleRetry(30_000) { starts++ }
        assertTrue(life.release())
        assertFalse(life.release())
        tasks.single().invoke()
        life.resume()
        life.requestRebind()
        life.scheduleRetry(1) { starts++ }
        assertFalse(life.takeRebind())
        assertFalse(life.retryPending)
        assertFalse(life.recordingRequested)
        assertTrue(life.released)
        assertEquals(1, tasks.size)
        assertEquals(1, cancelled)
        assertEquals(0, starts)
    }

    @Test fun pausedStorageWaitCannotBlockOrFinishANewerWait() {
        lateinit var previous: CameraLifetime.Storage
        lateinit var current: CameraLifetime.Storage
        life.resume()
        life.startStorage { token ->
            previous = token
            val cancel: () -> Unit = {
                assertFalse(life.ownsStorage(token))
                cancelled++
            }
            cancel
        }
        assertTrue(life.storagePending)
        life.scheduleRetry(5) { error("no retry during cleanup") }
        assertTrue(tasks.isEmpty())
        life.pause()
        assertFalse(life.storagePending)
        life.resume()
        life.startStorage { token ->
            current = token
            val cancel: () -> Unit = { cancelled++ }
            cancel
        }
        assertFalse(life.finishStorage(previous))
        assertTrue(life.ownsStorage(current))
        assertTrue(life.finishStorage(current))
        assertFalse(life.finishStorage(current))
        life.release()
        assertEquals(1, cancelled)
    }

    @Test fun releaseCancelsStorageAndRejectsLateCompletion() {
        lateinit var previous: CameraLifetime.Storage
        life.resume()
        life.startStorage { token ->
            previous = token
            val cancel: () -> Unit = { cancelled++ }
            cancel
        }
        life.release()
        assertFalse(life.finishStorage(previous))
        assertFalse(life.storagePending)
        assertEquals(1, cancelled)
        life.startStorage { error("no new storage work after release") }
    }

    @Test fun finalMotionDuringShutdownKeepsFileWithoutPostingANewAlert() {
        val segment = Segment("last", 1000, 1000)
        val session = IdleHold<String>()
        val file = CameraLifetime.FinalFile()
        life.resume()
        life.release()
        session.stop(awaitingFinalFile = true)
        val saved = mutableListOf<String>()
        file.onFinalize { forceKeep ->
            assertFalse(forceKeep)
            saved.addAll(session.onFinished(segment, RecordMode.MOTION).save.map { it.file })
        }
        assertTrue(saved.isEmpty())
        segment.onPerson(1200)
        life.ifLive { error("late notification") }
        file.onDrained(true)
        assertEquals(listOf("last"), saved)
        file.onDrained(false)
        file.onFinalize { error("duplicate finalization") }
    }

    @Test fun timeoutKeepsLastFileRegardlessOfCompletionOrder() {
        for (drainFirst in listOf(false, true)) {
            val file = CameraLifetime.FinalFile()
            val decisions = mutableListOf<Boolean>()
            if (drainFirst) file.onDrained(false)
            file.onFinalize { forceKeep -> decisions.add(forceKeep) }
            if (!drainFirst) file.onDrained(false)
            file.onDrained(true)
            assertEquals(listOf(true), decisions)
        }
    }

    @Test fun successfulDrainAllowsQuietFileDiscard() {
        val file = CameraLifetime.FinalFile()
        file.onDrained(true)
        val decisions = mutableListOf<Boolean>()
        file.onFinalize { decisions.add(it) }
        assertEquals(listOf(false), decisions)
    }

    @Test fun pausingRecordingKeepsRequestedLiveCameraChange() {
        life.resume()
        life.requestRebind()
        life.pause()
        life.scheduleRetry(5000) { starts++ }
        assertTrue(tasks.isEmpty())
        assertTrue(life.takeRebind())
        assertFalse(life.takeRebind())
        assertFalse(life.recordingRequested)
    }
}

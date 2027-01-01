package com.perch.cam.camera

import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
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

    private val attempts = mutableListOf<(String?) -> Unit>()
    private val setups = mutableListOf<String>()
    private var warnings = 0

    private fun initialize() {
        life.acquireProvider<String>(
            request = { attempts.add(it) },
            onFirstFailure = { warnings++ },
            onSetupFailure = { error("unexpected setup failure") },
            ready = { setups.add(it) }
        )
    }

    @Test fun synchronousFailureAndCachedFailuresWaitAndWarnOnlyOnce() {
        var calls = 0
        life.acquireProvider<String>(
            request = { complete ->
                calls++
                if (calls == 1) error("getInstance failed")
                complete(if (calls < 8) null else "ready")
            },
            onFirstFailure = { warnings++ },
            onSetupFailure = { error("unexpected setup failure") },
            ready = { setups.add(it) }
        )
        val waits = listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L)
        waits.forEachIndexed { index, wait ->
            assertEquals(index + 1, calls)
            assertEquals(index + 1, tasks.size)
            assertEquals(wait, delays[index])
            tasks[index]()
        }
        assertEquals(8, calls)
        assertEquals(1, warnings)
        assertEquals(listOf("ready"), setups)
        assertEquals(waits, delays)
    }

    @Test fun setupExceptionDoesNotEscapeOrRetryProvider() {
        var failures = 0
        life.acquireProvider<String>(
            request = { it("ready") },
            onFirstFailure = { warnings++ },
            onSetupFailure = { failures++ },
            ready = { error("setup failed") }
        )
        initialize()
        assertEquals(1, failures)
        assertEquals(0, warnings)
        assertTrue(attempts.isEmpty())
        assertTrue(tasks.isEmpty())
    }

    @Test fun duplicateRequestsTimersAndLateCompletionsCannotRepeatSetup() {
        initialize()
        initialize()
        attempts.single()(null)
        initialize()
        attempts.single()("late")
        attempts.single()(null)
        tasks.single()()
        tasks.single()()
        attempts.first()("stale")
        assertEquals(2, attempts.size)
        assertTrue(setups.isEmpty())
        attempts.last()("current")
        attempts.last()(null)
        attempts.last()("duplicate")
        initialize()
        assertEquals(2, attempts.size)
        assertEquals(1, tasks.size)
        assertEquals(listOf("current"), setups)
    }

    @Test fun releaseCancelsProviderTimerAndRejectsLateDelivery() {
        initialize()
        attempts.single()(null)
        life.release()
        assertEquals(1, cancelled)
        tasks.single()()
        initialize()
        attempts.single()("late")
        assertTrue(setups.isEmpty())
    }

    @Test fun releaseDuringProviderRequestIgnoresSuccessAndFailure() {
        initialize()
        life.release()
        attempts.single()("late")
        attempts.single()(null)
        assertTrue(setups.isEmpty())
        assertTrue(tasks.isEmpty())
        assertEquals(0, warnings)
    }

    @Test fun pauseKeepsProviderRecoverySeparateFromRecordingAndBinding() {
        initialize()
        attempts.single()(null)
        life.scheduleBindRetry { binds++ }
        life.resume()
        life.scheduleRetry(500L) { error("paused recording") }
        life.pause()
        assertEquals(1, cancelled)
        tasks.forEach { it() }
        attempts.last()("preview")
        assertEquals(1, binds)
        assertEquals(listOf("preview"), setups)
        assertFalse(life.canStartRecording)
    }

    @Test fun initialEnableBeforeProviderSuccessSurvivesRecovery() = runBlocking {
        val settings = MutableStateFlow(PerchSettings(continuousRecording = true))
        initialize()
        attempts.single()(null)
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            life.observeRecording(settings, { starts++ }, { error("unexpected pause") })
        }
        assertEquals(1, starts)
        assertTrue(life.recordingRequested)
        tasks.single()()
        attempts.last()("ready")
        assertTrue(life.canStartRecording)
        observer.cancelAndJoin()
    }

    @Test fun initialDisableAndUnobservedEnableDuringRecoveryStayPaused() = runBlocking {
        val disabled = PerchSettings(continuousRecording = false)
        val settings = MutableStateFlow(disabled)
        var stops = 0
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            life.observeRecording(settings, { starts++ }, { stops++ })
        }
        assertEquals(1, stops)
        initialize()
        attempts.single()(null)
        tasks.single()()
        // The provider completes between writes, before the collector can run.
        settings.value = disabled.copy(continuousRecording = true)
        attempts.last()("ready")
        assertFalse(life.canStartRecording)
        settings.value = disabled
        yield()
        assertEquals(0, starts)
        assertEquals(1, stops)
        assertFalse(life.recordingRequested)
        observer.cancelAndJoin()
    }

    @Test fun providerReadyBeforeForegroundWaitsForInitialCommandAndPauseCancelsRetry() = runBlocking {
        val settings = MutableStateFlow(PerchSettings(continuousRecording = true))
        initialize()
        attempts.single()("ready")
        assertFalse(life.canStartRecording)
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            life.observeRecording(settings, { starts++ }, {})
        }
        assertTrue(life.canStartRecording)
        life.scheduleRetry(1000L) { starts++ }
        settings.value = settings.value.copy(continuousRecording = false)
        yield()
        tasks.single()()
        assertEquals(1, cancelled)
        assertEquals(1, starts)
        assertFalse(life.canStartRecording)
        observer.cancelAndJoin()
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

package com.perch.cam.service

import com.perch.cam.camera.CameraEngineState
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.VideoQuality
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraStartupTest {
    private val settings = MutableStateFlow(PerchSettings(continuousRecording = true))
    private val engine = MutableStateFlow(CameraEngineState())
    private val startup = CameraStartup(settings, engine)
    private val updates = mutableListOf<CameraStatus>()

    private fun TestScope.watch() = backgroundScope.launch {
        startup.observe { updates.add(startup.status.value) }
    }

    @Test fun viewerWarningChecksCurrentStateBeforeObserverCatchesUp() = runTest {
        watch()
        advanceTimeBy(29_999)
        val requested = settings.value
        val waiting = engine.value
        assertEquals(false, startup.unavailable(requested, waiting))
        advanceTimeBy(1)
        runCurrent()
        assertEquals(true, startup.unavailable(requested, waiting))
        assertEquals(false, startup.unavailable(requested.copy(continuousRecording = false), waiting))
        assertEquals(false, startup.unavailable(requested, waiting.copy(isRecording = true)))
        assertEquals(false, startup.unavailable(requested,
            waiting.copy(isInitialized = true, isBound = true, actualQuality = VideoQuality.HD)))
    }

    @Test fun partialInitializationAndUnrelatedChangesKeepOriginalDeadline() = runTest {
        watch()
        advanceTimeBy(15_000)
        engine.value = engine.value.copy(isInitialized = true, isBound = true)
        settings.value = settings.value.copy(zoom = 2f)
        advanceTimeBy(14_999)
        assertEquals(CameraStatus.STARTING, startup.status.value)
        assertEquals(0, updates.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(CameraStatus.UNAVAILABLE, startup.status.value)
        engine.value = engine.value.copy(isNight = true)
        advanceTimeBy(90_000)
        assertEquals(listOf(CameraStatus.UNAVAILABLE), updates)
        engine.value = engine.value.copy(actualQuality = VideoQuality.HD, isBound = true)
        runCurrent()
        assertEquals(CameraStatus.BOUND, startup.status.value)
        assertEquals(2, updates.size)
    }

    @Test fun bindingWithoutInitializationDoesNotCountAndPauseResetsTheWait() = runTest {
        engine.value = engine.value.copy(actualQuality = VideoQuality.HD, isBound = true)
        watch()
        advanceTimeBy(29_000)
        settings.value = settings.value.copy(continuousRecording = false)
        runCurrent()
        assertEquals(CameraStatus.PAUSED, startup.status.value)
        advanceTimeBy(60_000)
        settings.value = settings.value.copy(continuousRecording = true)
        runCurrent()
        assertEquals(CameraStatus.STARTING, startup.status.value)
        advanceTimeBy(29_999)
        assertEquals(2, updates.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(CameraStatus.UNAVAILABLE, startup.status.value)
        settings.value = settings.value.copy(continuousRecording = false)
        runCurrent()
        assertEquals(CameraStatus.PAUSED, startup.status.value)
        assertEquals(4, updates.size)
    }

    @Test fun bindingCancelsTimeoutAndOnlyFirstRecordingStartRefreshesStatus() = runTest {
        watch()
        advanceTimeBy(29_000)
        engine.value = CameraEngineState(isInitialized = true, actualQuality = VideoQuality.HD, isBound = true)
        runCurrent()
        assertEquals(listOf(CameraStatus.BOUND), updates)
        advanceTimeBy(59_999)
        assertEquals(CameraStatus.BOUND, startup.status.value)
        engine.value = engine.value.copy(isRecording = true)
        runCurrent()
        assertEquals(2, updates.size)
        repeat(3) {
            engine.value = engine.value.copy(isRecording = false)
            runCurrent()
            engine.value = engine.value.copy(isRecording = true, isSavingClip = true)
            runCurrent()
        }
        assertEquals(2, updates.size)
    }

    private val bound = CameraEngineState(isInitialized = true, actualQuality = VideoQuality.HD, isBound = true)

    @Test fun onlyGapsShownAsMonitoringRefreshOnResume() = runTest {
        val recording = bound.copy(isRecording = true)
        engine.value = recording
        watch()
        runCurrent()
        assertEquals(1, updates.size)

        engine.value = bound
        advanceTimeBy(500)
        startup.onMonitoringPosted()
        runCurrent()
        assertEquals(1, updates.size)
        engine.value = recording
        runCurrent()
        assertEquals(2, updates.size)

        engine.value = bound
        advanceTimeBy(500)
        engine.value = recording
        runCurrent()
        assertEquals(2, updates.size)

        // The notification can sample a gap before the observer sees either transition.
        engine.value = bound
        startup.onMonitoringPosted()
        engine.value = recording
        runCurrent()
        assertEquals(3, updates.size)

        engine.value = bound
        advanceTimeBy(59_999)
        startup.onMonitoringPosted()
        runCurrent()
        advanceTimeBy(1)
        runCurrent()
        assertEquals(CameraStatus.NOT_RECORDING, startup.status.value)
    }

    private fun TestScope.expectGapWarning() {
        advanceTimeBy(59_999)
        assertEquals(CameraStatus.BOUND, startup.status.value)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(CameraStatus.NOT_RECORDING, startup.status.value)
        assertEquals(false, startup.unavailable(settings.value, engine.value))
    }

    @Test fun boundWithoutRecordingWarnsOnceLocallyDespiteUnrelatedChanges() = runTest {
        engine.value = bound
        watch()
        advanceTimeBy(30_000)
        engine.value = bound.copy(isNight = true)
        settings.value = settings.value.copy(zoom = 2f)
        advanceTimeBy(29_999)
        assertEquals(listOf(CameraStatus.BOUND), updates)
        assertEquals(false, startup.recordingGap(settings.value, engine.value))
        advanceTimeBy(1)
        runCurrent()
        val warning = startup.status.value
        val requested = settings.value
        assertEquals(true, startup.recordingGap(requested, bound))
        assertEquals(false, startup.recordingGap(requested, bound.copy(isRecording = true)))
        assertEquals(false, startup.recordingGap(requested, bound.copy(isBound = false)))
        assertEquals(false, startup.recordingGap(requested.copy(continuousRecording = false), bound))
        assertEquals("Not recording", warning.forDisplay(requested, bound).label)
        assertEquals(CameraStatus.BOUND, warning.forDisplay(requested, bound.copy(isRecording = true)))
        assertEquals(CameraStatus.STARTING, warning.forDisplay(requested, bound.copy(isBound = false)))
        assertEquals(CameraStatus.PAUSED, warning.forDisplay(requested.copy(continuousRecording = false), bound))
        assertEquals(false, startup.unavailable(settings.value, engine.value))
        advanceTimeBy(120_000)
        assertEquals(listOf(CameraStatus.BOUND, CameraStatus.NOT_RECORDING), updates)
        engine.value = bound.copy(isRecording = true)
        runCurrent()
        assertEquals(listOf(CameraStatus.BOUND, CameraStatus.NOT_RECORDING, CameraStatus.BOUND), updates)
    }

    @Test fun eachGapAfterSuccessGetsItsOwnDeadlineWithoutSegmentRefreshes() = runTest {
        engine.value = bound.copy(isRecording = true)
        watch()
        advanceTimeBy(90_000) // Motion mode can record without saving a clip.
        repeat(2) {
            engine.value = bound
            advanceTimeBy(59_999)
            engine.value = bound.copy(isRecording = true)
            advanceTimeBy(1_000)
        }
        assertEquals(listOf(CameraStatus.BOUND), updates)
        repeat(2) {
            engine.value = bound
            expectGapWarning()
            engine.value = bound.copy(isRecording = true)
            runCurrent()
            assertEquals(CameraStatus.BOUND, startup.status.value)
        }
        assertEquals(5, updates.size)
    }

    @Test fun pauseCancelsPendingAndVisibleWarningsAndResumeStartsFresh() = runTest {
        engine.value = bound
        watch()
        advanceTimeBy(59_999)
        settings.value = settings.value.copy(continuousRecording = false)
        advanceTimeBy(90_000)
        assertEquals(CameraStatus.PAUSED, startup.status.value)
        settings.value = settings.value.copy(continuousRecording = true)
        expectGapWarning()
        settings.value = settings.value.copy(continuousRecording = false)
        runCurrent()
        assertEquals(CameraStatus.PAUSED, startup.status.value)
    }

    @Test fun unbindSwitchesToStartupDeadlineAndRebindRestartsRecordingWait() = runTest {
        engine.value = bound
        watch()
        expectGapWarning()
        engine.value = bound.copy(isBound = false)
        runCurrent()
        assertEquals(CameraStatus.STARTING, startup.status.value)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(CameraStatus.UNAVAILABLE, startup.status.value)
        engine.value = bound
        advanceTimeBy(59_999)
        assertEquals(CameraStatus.BOUND, startup.status.value)
        engine.value = bound.copy(actualQuality = null)
        advanceTimeBy(5_000)
        assertEquals(CameraStatus.STARTING, startup.status.value)
        engine.value = bound
        expectGapWarning()
    }

    @Test fun shutdownCancelsRecordingWaitAndClearsVisibleWarningWithoutRefresh() = runTest {
        engine.value = bound
        val pending = watch()
        advanceTimeBy(59_999)
        pending.cancel()
        advanceTimeBy(90_000)
        assertEquals(listOf(CameraStatus.BOUND), updates)
        val active = watch()
        expectGapWarning()
        active.cancel()
        runCurrent()
        assertEquals(CameraStatus.BOUND, startup.status.value)
        assertEquals(listOf(CameraStatus.BOUND, CameraStatus.NOT_RECORDING), updates)
    }

    @Test fun pausedAtStartupThenBoundBeforeResumeNeedsOnlyOneUpdate() = runTest {
        settings.value = settings.value.copy(continuousRecording = false)
        val paused = CameraStartup(settings, engine)
        backgroundScope.launch { paused.observe { updates.add(paused.status.value) } }
        advanceTimeBy(60_000)
        assertEquals(CameraStatus.PAUSED, paused.status.value)
        engine.value = CameraEngineState(isInitialized = true, actualQuality = VideoQuality.HD, isBound = true)
        runCurrent()
        settings.value = settings.value.copy(continuousRecording = true)
        engine.value = engine.value.copy(isRecording = true)
        runCurrent()
        assertEquals(listOf(CameraStatus.BOUND), updates)
    }

    @Test fun failedRebindWhilePausedWarnsAfterResumeDespitePreviousQualityAndRecovers() = runTest {
        watch()
        engine.value = CameraEngineState(isInitialized = true, actualQuality = VideoQuality.HD, isBound = true)
        runCurrent()
        assertEquals(CameraStatus.BOUND, startup.status.value)
        settings.value = settings.value.copy(continuousRecording = false)
        runCurrent()
        engine.value = engine.value.copy(isBound = false)
        advanceTimeBy(60_000)
        assertEquals(CameraStatus.PAUSED, startup.status.value)

        settings.value = settings.value.copy(continuousRecording = true)
        advanceTimeBy(29_999)
        assertEquals(CameraStatus.STARTING, startup.status.value)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(CameraStatus.UNAVAILABLE, startup.status.value)

        engine.value = engine.value.copy(isBound = true, isRecording = true)
        runCurrent()
        assertEquals(CameraStatus.BOUND, startup.status.value)
        assertEquals(
            listOf(CameraStatus.BOUND, CameraStatus.PAUSED, CameraStatus.STARTING,
                CameraStatus.UNAVAILABLE, CameraStatus.BOUND),
            updates
        )
    }

    @Test fun shutdownCancelsPendingWarningAndFurtherUpdates() = runTest {
        val job = watch()
        advanceTimeBy(29_999)
        job.cancel()
        advanceTimeBy(60_000)
        settings.value = settings.value.copy(continuousRecording = false)
        runCurrent()
        assertEquals(0, updates.size)
    }
}

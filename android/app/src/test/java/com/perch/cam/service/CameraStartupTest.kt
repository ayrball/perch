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
        advanceTimeBy(60_000)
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

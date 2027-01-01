package com.perch.cam.service

import com.perch.cam.camera.CameraLifetime
import com.perch.cam.streaming.PublisherFrames
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RecordingShutdownTest {
    private val events = mutableListOf<String>()
    private val warnings = mutableListOf<String>()
    private val failures = mutableSetOf<String>()
    private val clip = CameraLifetime.FinalFile()
    private var timedOut = false
    private var reenter = false
    private val dispatcher = StandardTestDispatcher()
    private val serviceScope = CoroutineScope(dispatcher)
    private var callActive = true
    private var converterReleased = false
    private val frames = PublisherFrames<Any> { converterReleased = true }
    private var fatal = false

    private fun step(name: String) {
        events.add(name)
        if (reenter && name == "speaker") {
            reenter = false
            shutdown.run(ShutdownReason.OWNER_STOP)
        }
        if (name in failures) {
            if (fatal) throw AssertionError(name)
            error(name)
        }
    }

    private val shutdown = RecordingShutdown(
        markCleanStop = { step("clean stop") },
        cancelTimer = { step("timer") },
        stopAway = { step("away") },
        clearFamily = { step("family") },
        stopControl = { step("control") },
        stopSiren = { step("siren") },
        releaseSpeaker = { step("speaker") },
        releaseCamera = {
            step("camera")
            clip.tryStop { step("recording") }
            clip.onDrained(!timedOut)
        },
        releaseAlerts = { step("alerts") },
        releasePublisher = { step("publisher"); frames.release() },
        scheduleWhepRelease = {
            step("WHEP launch")
            launchWhepRelease(dispatcher, warn = { warnings.add("WHEP") }) { callActive = false }
        },
        releaseWakeLock = { step("wake lock") },
        stopBattery = { step("battery") },
        stopLifecycle = { step("lifecycle") },
        cancelScope = {
            serviceScope.cancel()
            step("scope")
        },
        resetVolume = { step("volume") },
        notifyListener = { step("listener") },
        removeForeground = { step("foreground") },
        stopSelf = { step("stopSelf") },
        warn = { warnings.add(it) }
    )

    private fun verifyCallTeardown() {
        assertEquals(false, serviceScope.isActive)
        assertEquals(true, callActive)
        dispatcher.scheduler.runCurrent()
        assertEquals(false, callActive)
    }

    private val cleanup = listOf(
        "timer", "away", "family", "control", "siren", "speaker", "camera", "recording",
        "alerts", "publisher", "WHEP launch", "wake lock", "battery", "lifecycle", "scope", "volume", "listener"
    )

    @Test fun ownerStopContinuesInOrderAndAcceptsLateClipOnce() {
        val failed = listOf("away", "control", "speaker", "publisher", "listener", "foreground")
        failures.addAll(failed)
        shutdown.run(ShutdownReason.OWNER_STOP)
        shutdown.run(ShutdownReason.DESTROY)
        clip.onFinalize { step("clip") }
        assertEquals(listOf("clean stop") + cleanup + listOf("foreground", "stopSelf", "clip"), events)
        assertEquals(failed, warnings)
    }

    @Test fun deniedForegroundStillStopsWithoutMarkingOwnerStop() {
        failures.add("listener")
        shutdown.run(ShutdownReason.FOREGROUND_DENIED)
        assertEquals(cleanup + "stopSelf", events)
    }

    @Test fun destroyAloneRunsCleanupOnceWithoutStoppingAgain() {
        failures.addAll(listOf("WHEP launch", "wake lock", "lifecycle", "scope"))
        repeat(2) { shutdown.run(ShutdownReason.DESTROY) }
        assertEquals(cleanup, events)
    }

    @Test fun cameraExceptionStillStopsPublishingAndClosesCallsAfterScopeCancellation() {
        failures.add("camera")
        shutdown.run(ShutdownReason.OWNER_STOP)
        assertEquals(listOf("clean stop") + (cleanup - "recording") + listOf("foreground", "stopSelf"), events)
        assertEquals(listOf("camera"), warnings)
        assertEquals(true, converterReleased)
        verifyCallTeardown()
    }

    @Test fun cameraTimeoutStopsBothStreamsWhilePublisherDefersOnlyConverterDisposal() {
        val run = checkNotNull(frames.start())
        check(frames.publish(run, Any()))
        frames.withFrame { target ->
            timedOut = true
            shutdown.run(ShutdownReason.OWNER_STOP)
            assertEquals(false, converterReleased)
            frames.deliver(target) { throw AssertionError("delivered after Stop") }
            verifyCallTeardown()
        }
        assertEquals(true, converterReleased)
        assertEquals(listOf("clean stop") + cleanup + listOf("foreground", "stopSelf"), events)
        clip.onFinalize { keep -> assertEquals(true, keep); step("clip") }
        assertEquals("clip", events.last())
    }

    @Test fun repeatedStopDuringCleanupDoesNotRepeatAnyStep() {
        reenter = true
        shutdown.run(ShutdownReason.OWNER_STOP)
        assertEquals(listOf("clean stop") + cleanup + listOf("foreground", "stopSelf"), events)
    }

    @Test fun fatalErrorsEscape() {
        fatal = true
        failures.add("speaker")
        assertThrows(AssertionError::class.java) { shutdown.run(ShutdownReason.DESTROY) }
    }
}

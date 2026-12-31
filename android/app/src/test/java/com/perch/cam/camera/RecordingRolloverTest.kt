package com.perch.cam.camera

import com.perch.cam.data.RecordMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingRolloverTest {
    private val lifetime = CameraLifetime { _, _ -> error("Unexpected scheduled task") }.apply { resume() }
    private val progress = CameraProgress()
    private var binding = progress.onBind(0)
    private var mode = RecordMode.MOTION
    private val segment = Segment("quiet", 0, 0)
    private var current: Segment<String>? = segment
    private val attempts = mutableListOf<Long>()
    private var warnings = 0

    private fun rolloverFor(file: Segment<String>) = RecordingRollover(
        lifetime,
        ownsRecording = { current === file },
        evaluate = { now, previous ->
            ClipPolicy.stopRequest(RecordMode.MOTION, mode, file, file.durationSeconds, 300, now, previous)
        },
        onFirstFailure = { warnings++ }
    )
    private val rollover = rolloverFor(segment)

    private fun status(now: Long, succeeds: Boolean = false, durationMs: Long = now) {
        val nanos = durationMs * 1_000_000L
        segment.noteDuration(nanos)
        val accepted = rollover.onStatus(now) {
            attempts.add(now)
            if (!succeeds) error("stop failed")
        }
        if (accepted) progress.onStatus(nanos, now, rollover.failing)
    }

    private fun watchdog(now: Long): String? {
        progress.onFrame(binding, now, now)
        return progress.restartReason(
            now, cameraOpen = true, recordingExpected = lifetime.recordingRequested && current != null,
            storageWait = false, rolloverFailedSinceMs = rollover.failureSince(now)
        )
    }

    @Test fun advancingStatusCannotHideAFailedIdleStopOrFloodTheLog() {
        for (now in 29_000L..45_000L step 10L) status(now)
        assertEquals(listOf(30_000L, 31_000L, 33_000L, 37_000L), attempts)
        assertEquals(1, warnings)
        assertNull(watchdog(45_000))
        assertEquals("recording_stalled", watchdog(45_001))
        assertEquals(45L, segment.durationSeconds)
    }

    @Test fun retryUsesElapsedTimeAndSuccessWaitsForFinalize() {
        status(30_000)
        status(30_999, durationMs = 200_000)
        status(31_000, succeeds = true, durationMs = 0)
        status(33_000)
        assertEquals(listOf(30_000L, 31_000L), attempts)
        assertFalse(rollover.acceptsProgress())
        assertNull(rollover.failureSince(50_000))
        assertEquals(200L, segment.durationSeconds)
    }

    @Test fun motionBeforeTheWatchdogCancelsTheDeadlineAndQuietStartsAFreshWait() {
        status(30_000)
        status(44_999)
        segment.onMotion(45_000)
        assertNull(watchdog(45_001))
        status(54_999)
        status(55_000)
        assertEquals(listOf(30_000L, 44_999L, 55_000L), attempts)
        assertEquals(55_000L, rollover.failureSince(55_000))
        segment.onPerson(55_001)
        status(60_000)
        assertFalse(rollover.failing)
        assertNull(watchdog(70_001))
        assertEquals(1, warnings)
    }

    @Test fun motionBetweenCallbacksMovesTheDeadlineToTheNextQuietPeriod() {
        status(30_000)
        segment.onMotion(38_000)
        status(49_000)
        assertNull(watchdog(49_000))
        assertEquals(48_000L, rollover.failureSince(49_000))
        status(63_000)
        assertNull(watchdog(63_000))
        assertEquals("recording_stalled", watchdog(63_001))
        assertEquals(1, warnings)
    }

    @Test fun watchdogCanSeeANewQuietPeriodBeforeTheNextStatus() {
        segment.onMotion(1_000)
        status(11_000)
        segment.onPerson(19_000)
        assertEquals(29_000L, rollover.failureSince(30_000))
        assertEquals(listOf(11_000L), attempts)
    }

    @Test fun modeChangeAfterMotionCannotInheritACancelledIdleStop() {
        status(30_000)
        segment.onMotion(38_000)
        mode = RecordMode.CONTINUOUS
        // The settings collector rechecks the request without calling stop.
        assertEquals(39_000L, rollover.failureSince(39_000))
        assertEquals(listOf(30_000L), attempts)
        status(50_000)
        assertNull(watchdog(50_000))
        assertNull(watchdog(54_000))
        assertEquals("recording_stalled", watchdog(54_001))
    }

    @Test fun durationLimitFirstSeenAfterMotionCannotInheritACancelledIdleStop() {
        status(30_000)
        segment.onMotion(38_000)
        status(50_000, durationMs = 300_000)
        assertEquals(48_000L, rollover.failureSince(50_000))
        assertNull(watchdog(50_000))
        assertNull(watchdog(63_000))
        assertEquals("recording_stalled", watchdog(63_001))
    }

    @Test fun modeStopOverlappingQuietKeepsTheOriginalDeadlineAcrossLaterChecks() {
        mode = RecordMode.CONTINUOUS
        status(2_000)
        segment.onMotion(5_000)
        mode = RecordMode.MOTION
        assertEquals(2_000L, rollover.failureSince(16_000))
        status(17_000)
        assertNull(watchdog(17_000))
        assertEquals("recording_stalled", watchdog(17_001))
    }

    @Test fun modeReturningBeforeQuietBreaksTheIntervalEvenWithoutAStatus() {
        mode = RecordMode.CONTINUOUS
        status(2_000)
        segment.onMotion(5_000)
        mode = RecordMode.MOTION
        assertNull(rollover.failureSince(10_000))
        status(18_000)
        assertEquals(18_000L, rollover.failureSince(18_000))
        assertNull(watchdog(18_000))
        assertEquals(1, warnings)
    }

    @Test fun activityBetweenChecksCannotExtendModeOrDurationDeadlines() {
        mode = RecordMode.CONTINUOUS
        status(2_000)
        segment.onMotion(10_000)
        status(21_000)
        assertEquals(2_000L, rollover.failureSince(21_000))
        assertEquals("recording_stalled", watchdog(21_000))

        mode = RecordMode.MOTION
        segment.onMotion(22_000)
        status(22_000)
        assertFalse(rollover.failing)
        status(23_000, durationMs = 300_000)
        segment.onPerson(31_000)
        status(42_000, durationMs = 301_000)
        assertEquals(23_000L, rollover.failureSince(42_000))
        assertEquals("recording_stalled", watchdog(42_000))
    }

    @Test fun modeChangesCannotBypassThePerFileLimitAndMotionCannotCancelAHardLimit() {
        for (now in 0L..8_000L step 100L) {
            mode = if (now % 200L == 0L) RecordMode.CONTINUOUS else RecordMode.MOTION
            status(now)
        }
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L), attempts)
        mode = RecordMode.MOTION
        status(8_100)
        assertFalse(rollover.failing)
        segment.onMotion(9_000)
        status(9_000, durationMs = 300_000)
        assertEquals(9_000L, rollover.failureSince(9_001))
        assertEquals(4, attempts.size)
        assertEquals(1, warnings)
    }

    @Test fun advancingDurationDuringFailuresCannotClearTheCameraRepairDelay() {
        for (now in listOf(0L, 30_000L, 90_000L)) {
            progress.onAutoRestart("recording_stalled", now)
            binding = progress.onBind(now)
        }
        for (now in 91_000L..209_000L step 1_000L) {
            status(now)
            assertNull(watchdog(now))
        }
        assertEquals("recording_stalled", watchdog(210_000))
        assertEquals(4, attempts.size)
    }

    private fun repairClosedCamera(): Long {
        for (now in listOf(0L, 30_000L, 90_000L)) {
            progress.onAutoRestart("camera_closed", now)
            binding = progress.onBind(now)
        }
        return 90_000L
    }

    @Test fun healthyPreviewCannotClearClosedCameraBackoffDuringRolloverFailure() {
        val start = repairClosedCamera()
        for (elapsed in 0L..119_000L step 1_000L) {
            status(start + elapsed, durationMs = elapsed)
            assertNull(watchdog(start + elapsed))
        }
        assertEquals(start + 30_000L, attempts.first())
        assertEquals("recording_stalled", watchdog(start + 120_000))
    }

    @Test fun pausingAfterAFailedRolloverLetsPreviewProveTheCameraRecovered() {
        val start = repairClosedCamera()
        for (elapsed in 0L..45_000L step 5_000L) {
            status(start + elapsed, durationMs = elapsed)
            assertNull(watchdog(start + elapsed))
        }
        assertTrue(rollover.failing)
        lifetime.pause()
        current = null
        progress.onRecordingEnd()
        assertNull(watchdog(start + 60_000))
        progress.onCameraClosed(start + 61_000)
        assertEquals("camera_closed", progress.restartReason(start + 76_001, false, false, false))
    }

    @Test fun pauseRebindAndReleaseExcludeLateStatusAndWatchdogWork() {
        status(30_000)
        lifetime.requestRebind()
        status(31_000)
        assertNull(rollover.failureSince(31_000))
        lifetime.takeRebind()
        lifetime.pause()
        status(32_000)
        assertNull(rollover.failureSince(32_000))
        lifetime.release()
        status(33_000)
        assertNull(rollover.failureSince(46_000))
        assertEquals(listOf(30_000L), attempts)
    }

    @Test fun finalizeDuringStopCannotCreditProgressToTheNextRecording() {
        mode = RecordMode.CONTINUOUS
        assertFalse(rollover.onStatus(100) { current = Segment("next", 100, 100) })
        assertFalse(rollover.acceptsProgress())
        assertNull(rollover.failureSince(20_000))
    }

    @Test fun lateEventsCannotStopAReplacementOrTransferTheOldDeadline() {
        status(30_000)
        current = null
        status(31_000)
        val next = Segment("next", 32_000, 32_000)
        current = next
        val replacement = rolloverFor(next)
        status(48_000)
        assertEquals(listOf(30_000L), attempts)
        assertNull(rollover.failureSince(48_000))
        assertNull(replacement.failureSince(48_000))
        mode = RecordMode.CONTINUOUS
        assertTrue(replacement.onStatus(48_000) { error("stop failed") })
        assertEquals(48_000L, replacement.failureSince(48_000))
        assertEquals(2, warnings)
    }
}

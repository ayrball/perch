package com.perch.cam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraProgressTest {
    private val progress = CameraProgress()
    private val initial = progress.onBind(0)
    private fun reason(t: Long, recording: Boolean = true) =
        progress.restartReason(t, cameraOpen = true, recordingExpected = recording, storageWait = false)

    @Test fun repeatedAndOlderDurationsCannotConcealAStalledFile() {
        progress.onStatus(1_000_000_000L, 1000)
        for (t in 2000L..16_000L step 1000) {
            progress.onFrame(initial, t, t)
            progress.onStatus(if (t % 2000 == 0L) 1_000_000_000L else 500_000_000L, t)
        }
        assertNull(reason(16_000))
        assertEquals("recording_stalled", reason(16_001))
    }

    @Test fun repeatedSensorTimestampCannotHideLostAnalysisWhileFileAdvances() {
        progress.onFrame(initial, 700, 100)
        progress.onFrame(initial, 700, 15_099)
        progress.onFrame(initial, 699, 15_100)
        progress.onStatus(14_000_000_000, 15_100)
        assertNull(reason(15_100))
        assertEquals("frames_stalled", reason(15_101))
    }

    @Test fun pausedRecordingStillChecksLiveFrames() {
        progress.onFrame(initial, 10, 14_000)
        assertNull(reason(27_000, false))
        assertEquals("frames_stalled", reason(29_001, false))
    }

    @Test fun slowFramesAndNewShortSegmentsCountAsProgress() {
        for (t in 14_000L..280_000L step 14_000L) {
            progress.onFrame(initial, t, t)
            progress.onRecordingStart(t - 13_000)
            progress.onStatus(1_000, t)
            assertNull(reason(t + 13_999))
        }
    }

    @Test fun oldCallbacksDoNotExtendGraceOnNewBinding() {
        progress.onBind(45_000)
        progress.onFrame(initial, Long.MAX_VALUE, 59_999)
        assertNull(reason(60_000, false))
        assertEquals("frames_stalled", reason(60_001, false))
    }

    @Test fun busyCameraHasTwoMinutesAndReopenRestartsGrace() {
        progress.onCameraClosed(3000)
        fun closed(t: Long, busy: Boolean) = progress.restartReason(t, false, true, false, busy)
        assertNull(closed(18_000, false))
        assertEquals("camera_closed", closed(18_001, false))
        assertNull(closed(123_000, true))
        assertEquals("camera_closed", closed(123_001, true))
        progress.onCameraOpen(124_000)
        assertNull(reason(139_000))
        assertEquals("recording_stalled", reason(139_001))
    }

    @Test fun waitingForSpaceDefersRecordingButStillProtectsLiveView() {
        progress.onFrame(initial, 1, 300_000)
        assertNull(progress.restartReason(300_000, true, true, true))
        assertEquals("frames_stalled", progress.restartReason(316_000, true, true, true))
        assertEquals("camera_closed", progress.restartReason(316_000, false, true, true))
    }

    @Test fun recoveringTheCameraDoesNotTurnOldDurationIntoNewProgress() {
        progress.onStatus(99_000, 5_000)
        progress.onCameraClosed(6_000)
        progress.onCameraOpen(67_000)
        progress.onFrame(initial, 1, 80_000)
        progress.onStatus(99_000, 80_000)
        assertNull(reason(82_000))
        assertEquals("recording_stalled", reason(82_001))
    }

    @Test fun recordingRetriesSlowDownWhenFramesStillArrive() {
        var now = 16_000L
        for (interval in listOf(30_000L, 60_000L, 120_000L, 120_000L)) {
            assertEquals("recording_stalled", reason(now))
            progress.onAutoRestart("recording_stalled", now)
            val id = progress.onBind(now)
            progress.onFrame(id, 1, now + interval - 1)
            assertNull(reason(now + interval - 1))
            now += interval
        }
        assertEquals("recording_stalled", reason(now))
    }

    @Test fun aSharedFailureCannotAlternateReasonsToBypassCooldown() {
        progress.onAutoRestart("recording_stalled", 16_000)
        progress.onBind(16_000)
        assertNull(reason(32_000))
        assertNull(progress.restartReason(32_000, false, true, false))
        assertEquals("recording_stalled", reason(46_000))
    }

    @Test fun healthyFilesClearTheDelayEvenWhenSegmentsRollOver() {
        for (now in listOf(16_000L, 46_000L, 106_000L)) {
            progress.onAutoRestart("recording_stalled", now)
            progress.onBind(now)
        }
        for (now in 107_000L..167_000L step 10_000L) {
            progress.onRecordingStart(now - 1)
            progress.onStatus(1_000_000L, now)
        }
        assertEquals("recording_stalled", reason(183_000))
    }

    @Test fun persistentAnalyzerFailureBacksOffButNeverBlocksRecorderRepair() {
        var t = 16_000L
        for (interval in listOf(60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L)) {
            assertEquals("frames_stalled", reason(t, false))
            progress.onAutoRestart("frames_stalled", t)
            val id = progress.onBind(t)
            progress.onFrame(id, 1, t + 1)
            assertEquals("recording_stalled", reason(t + 16_000))
            assertNull(reason(t + interval - 1, false))
            t += interval
        }
        assertEquals("frames_stalled", reason(t, false))
    }

    @Test fun sustainedDeliveryClearsBackoff() {
        progress.onAutoRestart("frames_stalled", 20_000)
        progress.onAutoRestart("frames_stalled", 80_000)
        val id = progress.onBind(80_000)
        for (t in 81_000L..141_000L step 10_000L) progress.onFrame(id, t, t)
        assertEquals("frames_stalled", reason(156_001, false))
    }
}

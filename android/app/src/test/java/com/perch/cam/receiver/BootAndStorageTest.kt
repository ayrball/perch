package com.perch.cam.receiver

import com.perch.cam.data.VideoQuality
import com.perch.cam.service.DowntimePolicy
import com.perch.cam.storage.StorageBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BootPolicyTest {

    private fun decide(
        action: String? = BootPolicy.ACTION_BOOT_COMPLETED,
        autoStart: Boolean = true,
        camera: Boolean = true,
        sdk: Int = 36,
        isCamera: Boolean = true,
        opens: Boolean = false,
        stopped: Boolean = false
    ) = BootPolicy.decide(action, autoStart, isCamera, camera, opens, stopped, sdk)

    @Test
    fun everyTriggerActionIsHandledAndNothingElse() {
        for (a in BootPolicy.TRIGGER_ACTIONS) assertEquals(a, BootDecision.ASK_TO_RESUME, decide(action = a))
        // The receiver is exported: arbitrary or missing actions must do nothing.
        assertEquals(BootDecision.IGNORE, decide(action = "com.evil.WAKE_CAMERA"))
        assertEquals(BootDecision.IGNORE, decide(action = null))
    }

    @Test
    fun aViewerPhoneNeverStartsTheCamera() {
        for (sdk in listOf(26, 30, 31, 36)) for (camera in listOf(true, false)) {
            assertEquals(BootDecision.IGNORE, decide(isCamera = false, sdk = sdk, camera = camera))
        }
    }

    @Test
    fun appUpdatesCountLikeBoots() {
        assertEquals(BootDecision.START_SERVICE, decide(action = BootPolicy.ACTION_MY_PACKAGE_REPLACED, sdk = 29))
        assertEquals(BootDecision.ASK_TO_RESUME, decide(action = BootPolicy.ACTION_MY_PACKAGE_REPLACED, sdk = 34))
    }

    @Test
    fun theUsersChoiceWins() {
        assertEquals(BootDecision.IGNORE, decide(autoStart = false))
        assertEquals(BootDecision.IGNORE, decide(autoStart = false, camera = false))
    }

    @Test
    fun aMissingCameraPermissionIsReportedNotIgnored() {
        assertEquals(BootDecision.ASK_FOR_PERMISSION, decide(camera = false))
        assertEquals(BootDecision.ASK_FOR_PERMISSION, decide(camera = false, sdk = 26))
    }

    @Test
    fun aPhoneThatMayOpenPerchNeedsNoTap() {
        for (sdk in 30..36) assertEquals("sdk $sdk", BootDecision.OPEN_PERCH, decide(opens = true, sdk = sdk))
        // Older Android starts the camera without lighting up the screen.
        for (sdk in 26..29) assertEquals("sdk $sdk", BootDecision.START_SERVICE, decide(opens = true, sdk = sdk))
        assertEquals(BootDecision.OPEN_PERCH, decide(action = BootPolicy.ACTION_MY_PACKAGE_REPLACED, opens = true))
        // The other rules still come first.
        assertEquals(BootDecision.IGNORE, decide(opens = true, autoStart = false))
        assertEquals(BootDecision.IGNORE, decide(opens = true, isCamera = false))
        assertEquals(BootDecision.ASK_FOR_PERMISSION, decide(opens = true, camera = false))
    }

    @Test
    fun aCameraThatItsOwnerStoppedDoesNotOpenByItself() {
        assertEquals(BootDecision.ASK_TO_RESUME, decide(opens = true, stopped = true))
    }

    @Test
    fun androidVersionDecidesBetweenStartingAndAsking() {
        for (sdk in 26..29) assertEquals("sdk $sdk", BootDecision.START_SERVICE, decide(sdk = sdk))
        for (sdk in 30..36) assertEquals("sdk $sdk", BootDecision.ASK_TO_RESUME, decide(sdk = sdk))
    }
}

class DowntimePolicyTest {

    @Test
    fun firstRunAndCleanStopsAreNotDowntime() {
        assertNull(DowntimePolicy.downtimeMs(lastBeatMs = 0, stoppedCleanly = false, nowMs = 10_000_000))
        assertNull(DowntimePolicy.downtimeMs(lastBeatMs = 1_000, stoppedCleanly = true, nowMs = 10_000_000))
    }

    @Test
    fun normalHeartbeatGapsAreIgnoredAndRealGapsReported() {
        val last = 1_000_000L
        assertNull(DowntimePolicy.downtimeMs(last, false, last + 90_000))
        assertEquals(15 * 60_000L, DowntimePolicy.downtimeMs(last, false, last + 15 * 60_000))
    }
}

class StorageBudgetTest {

    private val gb = 1024L * 1024L * 1024L

    @Test
    fun smallSegmentsStillKeepAOneGigabyteFloor() {
        assertEquals(StorageBudget.FLOOR_BYTES, StorageBudget.requiredFreeBytes(VideoQuality.HD, 1))
    }

    @Test
    fun longQhdFilesReserveTheirFullSizePlusEncoderAndSystemHeadroom() {
        val video = 2_475_000_000L
        assertEquals(video, VideoQuality.QHD.bytesPerSegment(30))
        val required = StorageBudget.requiredFreeBytes(VideoQuality.QHD, 30)
        assertEquals(video + video / 4 + gb / 2, required)
        assertTrue(required > 3 * gb)
    }

    @Test
    fun fourKReservesOnlyTheOneMinuteFileEvenAtTheLongestSetting() {
        for (minutes in listOf(1, 2, 10, 30)) {
            assertEquals(60L, VideoQuality.UHD.maxSegmentSeconds(minutes))
            assertEquals(150_000_000L, VideoQuality.UHD.bytesPerSegment(minutes))
            assertEquals(gb, StorageBudget.requiredFreeBytes(VideoQuality.UHD, minutes))
        }
    }

    @Test
    fun fallbackKeepsTheShorterRolloverAndUsesTheBoundEncoderRate() {
        for (requested in VideoQuality.entries) {
            for (bound in VideoQuality.entries) {
                for (minutes in listOf(1, 2, 5, 10, 15, 30)) {
                    val plan = StorageBudget.segmentPlan(requested, bound, minutes)
                    val seconds = if (requested == VideoQuality.UHD || bound == VideoQuality.UHD) 60L else minutes * 60L
                    val video = bound.bitrateBps * seconds / 8
                    assertEquals(seconds, plan.durationSeconds)
                    assertEquals(maxOf(gb, video + video / 4 + gb / 2), plan.requiredFreeBytes)
                }
            }
        }
    }

    @Test
    fun growsWithQualityAndLength() {
        assertTrue(StorageBudget.requiredFreeBytes(VideoQuality.FHD, 30) > StorageBudget.requiredFreeBytes(VideoQuality.FHD, 5))
        assertTrue(StorageBudget.requiredFreeBytes(VideoQuality.QHD, 10) > StorageBudget.requiredFreeBytes(VideoQuality.FHD, 10))
    }
}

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
        continuous: Boolean = true,
        camera: Boolean = true,
        sdk: Int = 36,
        isCamera: Boolean = true
    ) = BootPolicy.decide(action, autoStart, isCamera, continuous, camera, sdk)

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
        assertEquals(BootDecision.START_SERVICE, decide(action = BootPolicy.ACTION_MY_PACKAGE_REPLACED, sdk = 30))
        assertEquals(BootDecision.ASK_TO_RESUME, decide(action = BootPolicy.ACTION_MY_PACKAGE_REPLACED, sdk = 34))
    }

    @Test
    fun theUsersChoiceWins() {
        assertEquals(BootDecision.IGNORE, decide(autoStart = false))
        assertEquals(BootDecision.IGNORE, decide(continuous = false))
        assertEquals(BootDecision.IGNORE, decide(autoStart = false, camera = false))
    }

    @Test
    fun aMissingCameraPermissionIsReportedNotIgnored() {
        assertEquals(BootDecision.ASK_FOR_PERMISSION, decide(camera = false))
        assertEquals(BootDecision.ASK_FOR_PERMISSION, decide(camera = false, sdk = 26))
    }

    @Test
    fun androidVersionDecidesBetweenStartingAndAsking() {
        for (sdk in 26..30) assertEquals("sdk $sdk", BootDecision.START_SERVICE, decide(sdk = sdk))
        for (sdk in 31..36) assertEquals("sdk $sdk", BootDecision.ASK_TO_RESUME, decide(sdk = sdk))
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
    fun longHighQualitySegmentsNeedMuchMoreThanTheOldFlatMargin() {
        val required = StorageBudget.requiredFreeBytes(VideoQuality.UHD, 30) // ~4.5 GB of video
        assertTrue("required ${required / gb} GB", required > 5 * gb)
        assertTrue(required > VideoQuality.UHD.bytesPerSegment(30))
    }

    @Test
    fun growsWithQualityAndLength() {
        assertTrue(StorageBudget.requiredFreeBytes(VideoQuality.FHD, 30) > StorageBudget.requiredFreeBytes(VideoQuality.FHD, 5))
        assertTrue(StorageBudget.requiredFreeBytes(VideoQuality.UHD, 10) > StorageBudget.requiredFreeBytes(VideoQuality.FHD, 10))
    }
}

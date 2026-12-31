package com.perch.cam.ui

import com.perch.cam.viewer.CameraStatus
import com.perch.cam.viewer.LinkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveSheetTest {
    private fun online(access: String, family: Boolean = false) = LinkState.Online(
        requireNotNull(CameraStatus.from(mapOf("cameraId" to "cam", "access" to access), family))
    )

    @Test fun unavailableCameraHidesPersonHighlightsAndBoxesUntilRecovery() {
        val stale = requireNotNull(CameraStatus.from(mapOf(
            "cameraId" to "cam", "people" to 1, "motion" to true, "cameraUnavailable" to true,
            "objects" to listOf(mapOf("kind" to "person", "x" to 0, "y" to 0, "w" to 1, "h" to 1))
        )))
        assertEquals(false, stale.hasLivePerson)
        assertEquals(0, stale.liveObjects.size)
        assertEquals("Camera unavailable", now(stale))
        val recovered = stale.copy(cameraUnavailable = false)
        assertEquals(true, recovered.hasLivePerson)
        assertEquals(1, recovered.liveObjects.size)
        assertEquals("Person now", now(recovered))
    }

    @Test fun recordingActionsWaitForCameraConfirmation() {
        assertEquals("Pause requested", recordingAction(paused = false, requestedPause = true))
        assertEquals("Paused. Resume", recordingAction(paused = true, requestedPause = true))
        assertEquals("Resume requested", recordingAction(paused = true, requestedPause = false))
        assertEquals("Pause", recordingAction(paused = false, requestedPause = false))
        assertEquals("Pause", recordingAction(paused = false, requestedPause = null))
    }

    @Test fun openSaySurvivesDisconnectAndOwnerReconnect() {
        var sheet: LiveSheet? = LiveSheet.Say
        for (state in listOf(online("owner"), LinkState.Unreachable, LinkState.Connecting, online("owner"))) {
            sheet = retainedLiveSheet(sheet, state)
            assertEquals(LiveSheet.Say, sheet)
        }
    }

    @Test fun offlineNeverOpensSayOrKeepsMore() {
        assertEquals(LiveSheet.More, retainedLiveSheet(LiveSheet.More, online("owner")))
        for (state in listOf(LinkState.Unreachable, LinkState.Connecting)) {
            assertNull(retainedLiveSheet(null, state))
            assertNull(retainedLiveSheet(LiveSheet.More, state))
        }
    }

    @Test fun signOutAndNonOwnerAccessCloseBothSheets() {
        val denied = listOf(LinkState.SignedOut, online("live"), online("clips"), online("unknown"),
            online("owner", family = true))
        for (state in denied) {
            for (sheet in LiveSheet.entries) {
                val closed = retainedLiveSheet(sheet, state)
                assertNull(closed)
                assertNull(retainedLiveSheet(closed, LinkState.Connecting))
                assertNull(retainedLiveSheet(closed, online("owner")))
            }
        }
    }
}

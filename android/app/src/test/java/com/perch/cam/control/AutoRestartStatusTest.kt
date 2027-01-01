package com.perch.cam.control

import com.perch.cam.ui.liveStatusLabel
import com.perch.cam.ui.now
import com.perch.cam.ui.recordingLabel
import com.perch.cam.ui.restartNote
import com.perch.cam.util.MiniJson
import com.perch.cam.viewer.CameraStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AutoRestartStatusTest {
    @Test fun onlyOwnerReceivesRecoveryFields() = runBlocking {
        val fake = FakeBackend()
        var gap = false
        val backend = object : ControlBackend by fake {
            override suspend fun status() = fake.status().copy(
                autoRestarts = 2, lastAutoRestart = "frames_stalled",
                cameraUnavailable = !gap, recordingGap = gap, recording = false, paused = false
            )
        }
        val family = listOf(FamilyCode.create("Live", false), FamilyCode.create("Clips", true))
        val api = ControlApi(backend, guests = { family }) { "owner-token" }
        suspend fun status(token: String): Map<String, Any?> {
            val response = api.handle(ControlApi.Request("GET", "/api/status",
                headers = mapOf("authorization" to "Bearer $token")))
            assertEquals(200, response.status)
            return requireNotNull(MiniJson.parseObject(response.body))
        }

        val owner = status("owner-token")
        assertEquals(true, owner["cameraUnavailable"])
        assertEquals(2L, owner["autoRestarts"])
        assertEquals("frames_stalled", owner["lastAutoRestart"])
        val viewer = requireNotNull(CameraStatus.from(owner))
        assertEquals("Camera unavailable", now(viewer.copy(people = 1)))
        assertEquals("Camera unavailable", recordingLabel(viewer))
        assertFalse(requireNotNull(CameraStatus.from(owner, family = true)).cameraUnavailable)
        assertEquals("2 automatic restart attempts since the service started. Last trigger: video frames stopped arriving.",
            viewer.restartNote())

        assertFalse("recordingGap" in owner)
        for (code in family) assertFalse("cameraUnavailable" in status(code.token))
        gap = true
        val warning = status("owner-token")
        assertEquals(true, warning["recordingGap"])
        assertFalse(requireNotNull(CameraStatus.from(warning, family = true)).recordingGap)
        val active = requireNotNull(CameraStatus.from(warning))
        assertEquals("Not recording", recordingLabel(active))
        assertEquals("Not recording", liveStatusLabel(active.copy(people = 0, motion = false, siren = false)))
        assertEquals("Siren · Person now · Not recording", liveStatusLabel(active.copy(people = 1, siren = true)))
        for (code in family) {
            val guest = status(code.token)
            assertFalse("recordingGap" in guest)
            assertFalse(requireNotNull(CameraStatus.from(guest + ("recordingGap" to true))).recordingGap)
            assertFalse("cameraUnavailable" in guest)
            assertFalse(requireNotNull(CameraStatus.from(guest + ("cameraUnavailable" to true))).cameraUnavailable)
            assertFalse("autoRestarts" in guest)
            assertFalse("lastAutoRestart" in guest)
            assertNull(viewer.copy(access = if (code.clips) "clips" else "live").restartNote())
        }
    }

    @Test fun idleAndRecoveredCamerasDoNotWarn() {
        fun read(vararg fields: Pair<String, Any>) =
            requireNotNull(CameraStatus.from(mapOf("cameraId" to "cam", *fields)))
        val old = read("recording" to false)
        assertEquals("Live, not recording", now(old))
        assertEquals("Waiting for video", recordingLabel(old))
        assertFalse(old.recordingGap)
        assertFalse(read("recordingGap" to "true").recordingGap)
        assertFalse(read("recordingGap" to true, "paused" to true).recordingGap)
        assertFalse(read("recordingGap" to true, "recording" to true).recordingGap)
        assertFalse(read("recordingGap" to true, "cameraUnavailable" to true).recordingGap)
        assertFalse(read("cameraUnavailable" to "true").cameraUnavailable)
        assertFalse(read("cameraUnavailable" to true, "recording" to true).cameraUnavailable)
        assertEquals("Paused", now(read("cameraUnavailable" to true, "paused" to true)))
        assertFalse(read("cameraUnavailable" to false).cameraUnavailable)
    }

    @Test fun olderCameraHasNoRestartNote() {
        val viewer = requireNotNull(CameraStatus.from(mapOf("cameraId" to "cam-1")))
        assertEquals(0, viewer.autoRestarts)
        assertNull(viewer.lastAutoRestart)
        assertNull(viewer.restartNote())
    }

    @Test fun unknownTriggerKeepsCountAndHidesRawCode() {
        val viewer = requireNotNull(CameraStatus.from(mapOf(
            "cameraId" to "cam-1", "autoRestarts" to 1L, "lastAutoRestart" to "future_code"
        )))
        assertEquals("1 automatic restart attempt since the service started. Last trigger: unknown.",
            viewer.restartNote())
    }
}

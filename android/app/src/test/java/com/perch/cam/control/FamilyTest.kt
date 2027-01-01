package com.perch.cam.control

import com.perch.cam.detection.SoundGate
import com.perch.cam.detection.SoundTarget
import com.perch.cam.viewer.CameraStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FamilyTest {
    @Test fun revokeAndScope() = runBlocking {
        val live = FamilyCode.create("Hall", false)
        val playback = FamilyCode.create("Kitchen", true)
        var grants = FamilyCode.decode(FamilyCode.encode(listOf(live, playback)))
        assertEquals(2, grants.size)
        val api = ControlApi(FakeBackend(), guests = { grants }) { "owner" }
        suspend fun request(code: FamilyCode, path: String, method: String = "GET") =
            api.handle(ControlApi.Request(method, path, headers = mapOf("authorization" to "Bearer " + code.token)))
        val status = request(live, "/api/status")
        assertEquals(200, status.status)
        assertFalse(status.body.contains("account"))
        assertEquals(403, request(live, "/api/family").status)
        assertEquals(403, request(playback, "/api/family/" + live.id, "DELETE").status)
        val overview = api.handle(ControlApi.Request("GET", "/api/family", headers = mapOf("authorization" to "Bearer owner")))
        assertTrue(overview.body.contains("Hall"))
        assertFalse(overview.body.contains(live.token))
        assertEquals(403, request(live, "/api/events").status)
        assertEquals(200, request(playback, "/api/events").status)
        assertEquals(403, request(playback, "/api/settings", "POST").status)
        assertEquals(403, request(playback, "/api/recording", "POST").status)
        assertEquals(403, request(playback, "/api/events/1/audio").status)
        grants = grants.drop(1)
        assertEquals(401, request(live, "/api/status").status)
        assertEquals(200, request(playback, "/api/status").status)
    }

    @Test fun bothHomeAndAwayPassFamilyIdentityAndRecheckAfterNegotiation() = runBlocking {
        val viewer = FamilyCode.create("Guest", false)
        var grants = listOf(viewer)
        val fake = FakeBackend()
        val routes = mutableListOf<Boolean>()
        val backend = object : ControlBackend by fake {
            override suspend fun familyLive(offerSdp: String, token: String, away: Boolean): com.perch.cam.streaming.WhepAnswer {
                assertTrue(token == viewer.token)
                routes.add(away)
                return fake.openLive(offerSdp, away)
            }
        }
        val api = ControlApi(backend, guests = { grants }) { "owner" }
        suspend fun connect(away: Boolean, media: String = "video") = api.handle(
            ControlApi.Request("POST", "/api/whep", headers = mapOf(
                "authorization" to "Bearer " + viewer.token, "x-perch-away" to if (away) "1" else "0"
            ), body = "v=0\nm=$media")
        ).status
        assertEquals(403, connect(false, "audio"))
        assertEquals(201, connect(false))
        fake.openLiveResult = {
            grants = emptyList()
            com.perch.cam.streaming.WhepAnswer("s1", "v=0 answer")
        }
        assertEquals(401, connect(true))
        assertEquals(listOf(false, true), routes)
        assertEquals(listOf("s1"), fake.closedSessions)
    }

    @Test fun guestsCloseOnlyTheirOwnSessions() = runBlocking {
        val a = FamilyCode.create("A", false)
        val b = FamilyCode.create("B", false)
        val api = ControlApi(FakeBackend(), guests = { listOf(a, b) }) { "owner" }
        fun header(code: FamilyCode) = mapOf("authorization" to "Bearer " + code.token)
        assertEquals(201, api.handle(ControlApi.Request("POST", "/api/whep", headers = header(a), body = "v=0\nm=video")).status)
        assertEquals(403, api.handle(ControlApi.Request("DELETE", "/api/whep/s1", headers = header(b))).status)
        assertEquals(200, api.handle(ControlApi.Request("DELETE", "/api/whep/s1", headers = header(a))).status)
    }

    @Test fun familyIsVideoOnly() {
        val code = FamilyCode.create("Test", false)
        assertTrue(code.allows("POST", "/api/whep", "m=video"))
        assertFalse(code.allows("POST", "/api/whep", "m=video\nm=audio"))
        assertFalse(code.allows("POST", "/api/whep", "m=audio"))
        assertFalse(code.allows("POST", "/api/say", ""))
        assertFalse(code.allows("GET", "/api/clips/42/video", ""))
        assertTrue(FamilyCode.create("Family", true).allows("GET", "/api/clips/42/video", ""))
        assertEquals("&guest=" + code.id, FamilyCode.selector(code.token))
        assertEquals("", FamilyCode.selector("other-token"))
    }

    @Test fun soundLabelsAndCooldown() {
        val gate = SoundGate()
        val clip = { SoundTarget.CLIP }
        assertNull(gate.accept("Music", 1f, 100, clip))
        assertNull(gate.accept("Bark", 0.1f, 100, clip))
        assertNotNull(gate.accept("Bark", 0.9f, 101, clip))
        assertNull(gate.accept("Bark", 0.9f, 150, clip))
        assertNotNull(gate.accept("Fire alarm", 0.9f, 155, clip))
        assertNotNull(gate.accept("Bark", 0.9f, 60101, clip))
    }

    @Test fun healthFromStatus() {
        val status = CameraStatus.from(mapOf("cameraId" to "test", "access" to "clips",
            "battery" to mapOf("charging" to true), "storage" to mapOf("freeBytes" to 8000),
            "backup" to mapOf("state" to "connected", "pending" to 4)))!!
        assertEquals("clips", status.access)
        assertEquals(4, status.backupQueue)
        assertTrue(status.charging)
        assertEquals(8000L, status.freeBytes)
    }
}

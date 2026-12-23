package com.perch.cam.control

import com.perch.cam.camera.FaceBox
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.VideoQuality
import com.perch.cam.streaming.BadOfferException
import com.perch.cam.streaming.TooManyViewersException
import com.perch.cam.streaming.WhepAnswer
import com.perch.cam.util.MiniJson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeBackend : ControlBackend {
    var flashlightSupported = true
    var flashlight = false
    var sirenSeconds: Int? = null
    var sirenStops = 0
    var flips = 0
    var currentQuality = "1080p"
    var lastEventLimit = -1

    override suspend fun status() = StatusSnapshot(
        deviceName = "Test Phone",
        cameraId = "cam-1",
        cameraName = "Porch",
        hosts = listOf("192.168.1.5", "100.101.1.2"),
        recordMode = "MOTION",
        savingClip = false,
        lastClipAt = null,
        viewers = 0,
        timestamp = 1_700_000_000_000,
        recording = true,
        recordingSeconds = 252,
        segmentMinutes = 5,
        streaming = false,
        streamState = "IDLE",
        motion = false,
        faceCount = 1,
        faces = listOf(FaceBox(0.1f, 0.2f, 0.3f, 0.4f)),
        flashlight = flashlight,
        camera = "back",
        videoQuality = currentQuality,
        throttled = false,
        sirenActive = sirenSeconds != null,
        battery = BatteryInfo(92, true, 33.4f),
        storage = StorageInfo(100, 8_589_934_592, 5_000),
        backup = BackupInfo("connected", "me@example.com", true, 15, 2, 40, 4_200_000_000, null)
    )

    var eventList = listOf(AlertEvent(id = 7, type = AlertType.MOTION, title = "Motion Detected", description = "d", timestamp = 5))
    var clipList = emptyList<RecordingItem>()
    var perchSettings = PerchSettings(cameraName = "Porch", controlToken = "secret", googleDriveAccount = "me@example.com")
    var openLiveResult: () -> WhepAnswer = { WhepAnswer("s1", "v=0 answer") }
    val closedSessions = mutableListOf<String>()

    override suspend fun events(limit: Int, from: Long, to: Long): List<AlertEvent> {
        lastEventLimit = limit
        return eventList.filter { it.timestamp in from until to }
    }
    override suspend fun event(id: Long) = eventList.firstOrNull { it.id == id }
    override suspend fun clips(from: Long, to: Long) = clipList
    override suspend fun clip(id: Long) = clipList.firstOrNull { it.id == id }
    override fun currentClipStart(): Long? = null
    override fun settings() = RemoteSettings.from(perchSettings)
    override fun updateSettings(change: RemoteSettingsChange) { perchSettings = change.applyTo(perchSettings) }
    override suspend fun openLive(offerSdp: String) = openLiveResult()
    override suspend fun closeLive(sessionId: String) = (sessionId == "s1").also { if (it) closedSessions.add(sessionId) }

    override fun setFlashlight(on: Boolean?): Boolean {
        if (!flashlightSupported) return false
        flashlight = on ?: !flashlight
        return true
    }

    override fun startSiren(seconds: Int) { sirenSeconds = seconds }
    override fun stopSiren() { sirenStops++; sirenSeconds = null }
    override fun flipCamera() { flips++ }
    override fun setQuality(quality: VideoQuality) { currentQuality = quality.label }
}

class ControlApiTest {

    private val token = "secret-token-123"
    private val backend = FakeBackend()
    private val api = ControlApi(backend) { token }

    private fun call(
        method: String,
        path: String,
        body: String = "",
        auth: String? = "Bearer $token",
        query: Map<String, String> = emptyMap()
    ): ControlApi.Response = runBlocking {
        val headers = if (auth != null) mapOf("authorization" to auth) else emptyMap()
        api.handle(ControlApi.Request(method, path, query, headers, body))
    }

    private fun json(response: ControlApi.Response) = MiniJson.parseObject(response.body)!!

    @Test
    fun rejectsMissingWrongAndMalformedCredentials() {
        assertEquals(401, call("GET", "/api/status", auth = null).status)
        assertEquals(401, call("GET", "/api/status", auth = "Bearer nope").status)
        assertEquals(401, call("GET", "/api/status", auth = token).status) // no "Bearer " prefix
        assertEquals(401, call("GET", "/api/status", auth = "Bearer ").status)
    }

    @Test
    fun refusesEverythingWhenNoTokenIsConfigured() {
        val open = ControlApi(backend) { "" }
        val response = runBlocking {
            open.handle(ControlApi.Request("GET", "/api/status", headers = mapOf("authorization" to "Bearer ")))
        }
        assertEquals(401, response.status)
    }

    @Test
    fun statusMatchesTheDocumentedShape() {
        val response = call("GET", "/api/status")
        assertEquals(200, response.status)
        val status = json(response)
        assertEquals("Test Phone", status["deviceName"])
        assertEquals(true, status["recording"])
        assertEquals(252L, status["recordingSeconds"])
        assertEquals(false, status["sirenActive"])
        @Suppress("UNCHECKED_CAST")
        val battery = status["battery"] as Map<String, Any?>
        assertEquals(92L, battery["percent"])
        assertEquals(true, battery["charging"])
        @Suppress("UNCHECKED_CAST")
        val backup = status["backup"] as Map<String, Any?>
        assertEquals("connected", backup["state"])
        assertNull(backup["quotaTotalBytes"])
        assertTrue(backup.containsKey("quotaTotalBytes"))
        @Suppress("UNCHECKED_CAST")
        val faces = status["faces"] as List<Map<String, Any?>>
        assertEquals(1, faces.size)
        assertNotNull(faces[0]["w"])
    }

    @Test
    fun eventsAreClampedAndSerialized() {
        val response = call("GET", "/api/events", query = mapOf("limit" to "99999"))
        assertEquals(200, response.status)
        assertEquals(ControlApi.MAX_EVENT_LIMIT, backend.lastEventLimit)
        assertTrue(response.body.startsWith("[{"))
        assertTrue(response.body.contains("\"type\":\"MOTION\""))

        call("GET", "/api/events", query = mapOf("limit" to "abc"))
        assertEquals(ControlApi.DEFAULT_EVENT_LIMIT, backend.lastEventLimit)
    }

    @Test
    fun flashlightSetsTogglesAndReportsUnsupportedCameras() {
        assertEquals(200, call("POST", "/api/flashlight", """{"on":true}""").status)
        assertTrue(backend.flashlight)
        assertEquals(200, call("POST", "/api/flashlight").status) // toggle
        assertFalse(backend.flashlight)

        assertEquals(400, call("POST", "/api/flashlight", """{"on":"yes"}""").status)
        assertEquals(400, call("POST", "/api/flashlight", "not json").status)

        backend.flashlightSupported = false
        assertEquals(409, call("POST", "/api/flashlight", """{"on":true}""").status)
    }

    @Test
    fun sirenUsesDefaultClampsAndStops() {
        assertEquals(200, call("POST", "/api/siren").status)
        assertEquals(ControlApi.DEFAULT_SIREN_SECONDS, backend.sirenSeconds)

        call("POST", "/api/siren", """{"seconds":100000}""")
        assertEquals(ControlApi.MAX_SIREN_SECONDS, backend.sirenSeconds)
        call("POST", "/api/siren", """{"seconds":0}""")
        assertEquals(1, backend.sirenSeconds)

        assertEquals(400, call("POST", "/api/siren", """{"seconds":"long"}""").status)

        val stopped = call("POST", "/api/siren/stop")
        assertEquals(200, stopped.status)
        assertEquals(1, backend.sirenStops)
        assertEquals(false, json(stopped)["sirenActive"])
    }

    @Test
    fun sirenStatusIsAlwaysPresentInActionResponses() {
        listOf("/api/camera/flip", "/api/siren/stop").forEach {
            assertTrue(json(call("POST", it)).containsKey("sirenActive"))
        }
    }

    @Test
    fun flipAndQualityValidateInput() {
        assertEquals(200, call("POST", "/api/camera/flip").status)
        assertEquals(1, backend.flips)

        assertEquals(200, call("POST", "/api/quality", """{"quality":"720p"}""").status)
        assertEquals("720p", backend.currentQuality)
        assertEquals(400, call("POST", "/api/quality", """{"quality":"8K"}""").status)
        assertEquals(400, call("POST", "/api/quality", "{}").status)
        assertEquals("720p", backend.currentQuality)
    }

    @Test
    fun wrongMethodAndUnknownRoutes() {
        assertEquals(405, call("POST", "/api/status").status)
        assertEquals(405, call("GET", "/api/siren").status)
        assertEquals(404, call("GET", "/api/nope").status)
        assertEquals(200, call("GET", "/api/status/").status) // trailing slash tolerated
    }
}

class AuthThrottleTest {

    @Test
    fun blocksAfterRepeatedFailuresUntilTheWindowPasses() {
        val throttle = AuthThrottle(maxFailures = 3, windowMs = 1000)
        repeat(3) { throttle.recordFailure("1.2.3.4", now = 100L * it) }

        assertTrue(throttle.isBlocked("1.2.3.4", now = 500))
        assertFalse("other addresses are unaffected", throttle.isBlocked("5.6.7.8", now = 500))
        assertFalse("window expired", throttle.isBlocked("1.2.3.4", now = 5_000))
    }

    @Test
    fun successClearsTheFailureCount() {
        val throttle = AuthThrottle(maxFailures = 2, windowMs = 1000)
        throttle.recordFailure("a", 0)
        throttle.recordSuccess("a")
        throttle.recordFailure("a", 10)
        assertFalse(throttle.isBlocked("a", 20))
    }
}

class LiveClipAndSettingsRoutesTest {

    private val backend = FakeBackend()
    private val api = ControlApi(backend) { "t" }

    private fun call(method: String, path: String, body: String = "", auth: String? = "Bearer t") = runBlocking {
        api.handle(ControlApi.Request(method, path, emptyMap(), auth?.let { mapOf("authorization" to it) } ?: emptyMap(), body))
    }

    @Test
    fun liveVideoAnswersWithTheSessionAddress() {
        val r = call("POST", "/api/whep", "v=0 offer")
        assertEquals(201, r.status)
        assertEquals("application/sdp", r.contentType)
        assertEquals(listOf("Location: /api/whep/s1"), r.headers)
        assertEquals(200, call("DELETE", "/api/whep/s1").status)
        assertEquals(listOf("s1"), backend.closedSessions)
        assertEquals(404, call("DELETE", "/api/whep/other").status)
    }

    @Test
    fun liveVideoReportsBadOffersAndFullCameras() {
        assertEquals(400, call("POST", "/api/whep", "hello").status)
        backend.openLiveResult = { throw BadOfferException("x") }
        assertEquals(400, call("POST", "/api/whep", "v=0").status)
        backend.openLiveResult = { throw TooManyViewersException() }
        assertEquals(503, call("POST", "/api/whep", "v=0").status)
    }

    @Test
    fun everyNewRouteNeedsTheToken() {
        for ((m, p) in listOf(
            "POST" to "/api/whep", "DELETE" to "/api/whep/s1", "GET" to "/api/settings", "POST" to "/api/settings",
            "GET" to "/api/events/7/snapshot", "GET" to "/api/clips/1/video"
        )) assertEquals("$m $p", 401, call(m, p, "v=0", auth = null).status)
        assertTrue(backend.closedSessions.isEmpty())
    }

    @Test
    fun remoteSettingsNeverContainSecrets() {
        val body = call("GET", "/api/settings").body
        assertFalse(body.contains("secret"))
        assertFalse(body.contains("me@example.com"))
    }

    @Test
    fun remoteSettingsChangeOnlyWhatWasSent() {
        assertEquals(200, call("POST", "/api/settings", """{"recordMode":"CONTINUOUS","driveKeepDays":30}""").status)
        assertEquals(RecordMode.CONTINUOUS, backend.perchSettings.recordMode)
        assertEquals(30, backend.perchSettings.driveKeepDays)
        assertEquals("Porch", backend.perchSettings.cameraName)
        assertEquals("secret", backend.perchSettings.controlToken)
    }

    @Test
    fun aBadSettingChangesNothing() {
        val before = backend.perchSettings
        for (bad in listOf(
            """{"driveKeepDays":-1}""", """{"driveKeepDays":"7"}""", """{"motionSensitivity":2}""", """{"cameraName":"  "}""",
            """{"recordMode":"OFF"}""", """{"controlToken":"x"}""", """{"cameraName":"Ok","recordMode":null}"""
        )) assertEquals(bad, 400, call("POST", "/api/settings", bad).status)
        assertEquals(before, backend.perchSettings)
    }

    @Test
    fun eventsSayWhereTheirClipIs() {
        backend.eventList = listOf(AlertEvent(id = 1, type = AlertType.MOTION, title = "", description = "", timestamp = 50_000))
        backend.clipList = listOf(RecordingItem(id = 9, filePath = "/private/path.mp4", fileName = "a", durationSeconds = 20, fileSizeBytes = 5, startedAtTimestamp = 45_000))
        val body = call("GET", "/api/events").body
        assertTrue(body, body.contains(""""clipState":"ready","clipId":9"""))
        assertFalse("file paths stay on the phone", body.contains("/private"))
    }

    @Test
    fun aMissingFileIsNotFound() {
        backend.clipList = listOf(RecordingItem(id = 9, filePath = "/nope.mp4", fileName = "a", durationSeconds = 20, fileSizeBytes = 5))
        assertEquals(404, call("GET", "/api/clips/9/video").status)
        assertEquals(404, call("GET", "/api/clips/8/video").status)
        assertEquals(404, call("GET", "/api/clips/..%2F9/video").status)
        assertEquals(404, call("GET", "/api/events/7/snapshot").status)
    }
}

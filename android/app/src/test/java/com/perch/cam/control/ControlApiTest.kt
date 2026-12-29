package com.perch.cam.control

import com.perch.cam.camera.CameraEngine
import com.perch.cam.detection.Box
import com.perch.cam.detection.DetectedObject
import com.perch.cam.detection.ObjectKind
import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.SavedMessage
import java.io.File
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.RecordingItem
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
    var zoom = 1f
    var exposure = 0
    var focus: Pair<Float, Float>? = null
    var fixedFocus = false
    var restarts = 0
    val said = mutableListOf<SavedMessage>()
    val store = MessageStore(File(System.getProperty("java.io.tmpdir"), "perch-test-${System.nanoTime()}").apply { deleteOnExit() })
    var visitorAudio: File? = null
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
        objects = listOf(
            DetectedObject(ObjectKind.PERSON, Box(0.1f, 0.2f, 0.3f, 0.4f), 0.9f),
            DetectedObject(ObjectKind.VEHICLE, Box(0.5f, 0.5f, 0.3f, 0.4f), 0.9f)
        ),
        flashlight = flashlight,
        camera = "back",
        videoQuality = perchSettings.videoQuality.label,
        supportedQualities = listOf("720p", "1080p"),
        paused = !perchSettings.continuousRecording,
        night = false,
        zoom = zoom,
        exposure = exposure,
        limits = CameraEngine.Limits(1f, 8f, -12, 12, true),
        canHear = true,
        inCall = false,
        speaking = false,
        throttled = false,
        sirenActive = sirenSeconds != null,
        battery = BatteryInfo(92, true, 33.4f),
        storage = StorageInfo(100, 8_589_934_592, 5_000),
        backup = BackupInfo("connected", "me@example.com", true, 15, 2, 40, 4_200_000_000, null),
        service = "https://perch.example.com"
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
    override suspend fun clips(from: Long, to: Long) = clipList.filter {
        it.startedAt < to && it.endedAt + 1_000 >= from
    }.sortedWith(compareByDescending<RecordingItem> { it.startedAt }.thenByDescending { it.id }).take(20_000)
    override suspend fun clip(id: Long) = clipList.firstOrNull { it.id == id }
    override fun currentClipStart(): Long? = null
    override fun settings() = RemoteSettings(perchSettings, micAllowed = true, driveConnected = false)
    override fun updateSettings(change: (PerchSettings) -> PerchSettings) { perchSettings = change(perchSettings) }
    var openedFromAway: Boolean? = null
    override suspend fun openLive(offerSdp: String, away: Boolean) = openLiveResult().also { openedFromAway = away }
    override suspend fun closeLive(sessionId: String) = (sessionId == "s1").also { if (it) closedSessions.add(sessionId) }

    override fun setFlashlight(on: Boolean?): Boolean {
        if (!flashlightSupported) return false
        flashlight = on ?: !flashlight
        return true
    }

    override fun startSiren(seconds: Int) { sirenSeconds = seconds }
    override fun stopSiren() { sirenStops++; sirenSeconds = null }
    override fun flipCamera() { flips++ }
    var ready = true
    override fun adjustCamera(zoom: Float?, exposure: Int?): Boolean {
        if (!ready) return false
        zoom?.let { this.zoom = it }; exposure?.let { this.exposure = it }
        return true
    }
    override fun focusAt(x: Float, y: Float): Boolean { focus = x to y; return !fixedFocus }
    override fun restartCamera() { restarts++ }
    override fun messages() = store.all()
    override fun addTextMessage(text: String) = store.addText(text)
    override fun addVoiceMessage(name: String, audio: ByteArray, seconds: Int) = store.addVoice(name, audio, seconds)
    override fun removeMessage(id: String) = store.remove(id)
    override fun messageAudio(id: String) = store.audio(id)
    override fun play(message: SavedMessage) { said += message }
    override fun visitorMessage(event: AlertEvent) = visitorAudio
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
    fun sparsePageFindsTheOldestClipBeyondTheDatabaseRowLimit() {
        val first = AlertEvent(id = 1, type = AlertType.MOTION, title = "", description = "", timestamp = 31_000)
        backend.eventList = listOf(first.copy(id = 2, timestamp = 600_031_000), first)
        backend.clipList = (1L..20_001L).map { id ->
            RecordingItem(id = id, filePath = "", fileName = "clip", durationSeconds = 30,
                fileSizeBytes = 5, startedAtTimestamp = id * 30_000L)
        }
        val body = call("GET", "/api/events").body
        val events = MiniJson.parseObject("""{"page":$body}""")!!["page"] as List<*>
        assertEquals(listOf(20_001L, 1L), events.map { (it as Map<*, *>)["clipId"] })
    }

    @Test
    fun truncatedWindowDoesNotHideAnExactMatchBehindARoundedTail() {
        val early = AlertEvent(id = 1, type = AlertType.MOTION, title = "", description = "", timestamp = 40_500)
        backend.eventList = listOf(early.copy(id = 2, timestamp = 600_031_000), early)
        val exact = RecordingItem(id = 1, filePath = "", fileName = "clip", durationSeconds = 60,
            fileSizeBytes = 5, startedAtTimestamp = 10_000)
        backend.clipList = listOf(exact, exact.copy(id = 2, durationSeconds = 30)) +
            (3L..20_001L).map { id -> exact.copy(id = id, startedAtTimestamp = id * 30_000L) }
        val body = call("GET", "/api/events").body
        val events = MiniJson.parseObject("""{"page":$body}""")!!["page"] as List<*>
        assertEquals(listOf(20_001L, 1L), events.map { (it as Map<*, *>)["clipId"] })
    }

    @Test
    fun adjacentRecordingsMatchTheSameWayInASingleEventAndAFullPage() {
        val earlier = AlertEvent(id = 1, type = AlertType.MOTION, title = "", description = "", timestamp = 39_999)
        backend.eventList = listOf(earlier.copy(id = 2, timestamp = 40_200), earlier)
        val previous = RecordingItem(id = 7, filePath = "", fileName = "a", durationSeconds = 30,
            fileSizeBytes = 5, startedAtTimestamp = 10_000)
        backend.clipList = listOf(previous, previous.copy(id = 8, startedAtTimestamp = 40_000, localAvailable = false))
        fun page(to: Long): List<*> {
            val response = call("GET", "/api/events", query = mapOf("to" to to.toString()))
            assertEquals(200, response.status)
            return MiniJson.parseObject("""{"page":${response.body}}""")!!["page"] as List<*>
        }
        val single = page(40_000).single() as Map<*, *>
        val full = page(50_000)
        assertEquals(7L, single["clipId"])
        assertEquals(single, full.last())
        assertEquals("deleted", (full.first() as Map<*, *>)["clipState"])
    }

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
        val objects = status["objects"] as List<Map<String, Any?>>
        assertEquals(1L, status["people"])
        assertEquals(listOf("person", "vehicle"), objects.map { it["kind"] })
        assertNotNull(objects[0]["w"])
        assertEquals(8.0, ((status["limits"] as Map<*, *>)["maxZoom"] as Number).toDouble(), 0.0)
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
    fun theCameraCanBeFlippedRestartedAndPaused() {
        assertEquals(200, call("POST", "/api/camera/flip").status)
        assertEquals(1, backend.flips)

        assertEquals(200, call("POST", "/api/camera/restart").status)
        assertEquals(1, backend.restarts)
        assertEquals(true, json(call("POST", "/api/recording", """{"on":false}"""))["paused"])
        assertEquals(400, call("POST", "/api/recording", "{}").status)
        assertEquals(false, json(call("POST", "/api/recording", """{"on":true}"""))["paused"])
    }

    @Test
    fun zoomExposureAndFocusTakeAnySubset() {
        assertEquals(200, call("POST", "/api/camera", """{"zoom":2.5}""").status)
        assertEquals(200, call("POST", "/api/camera", """{"exposure":-3,"focus":{"x":0.25,"y":1}}""").status)
        assertEquals(2.5f, backend.zoom)
        assertEquals(-3, backend.exposure)
        assertEquals(0.25f to 1f, backend.focus)
        for (bad in listOf("""{"zoom":"2"}""", """{"focus":{"x":2,"y":0}}""", """{"focus":5}""", "[]")) {
            assertEquals(bad, 400, call("POST", "/api/camera", bad).status)
        }
        backend.ready = false
        assertEquals(409, call("POST", "/api/camera", """{"zoom":3}""").status)
        assertEquals(2.5f, backend.zoom)
        backend.fixedFocus = true
        assertEquals(409, call("POST", "/api/camera", """{"focus":{"x":0.5,"y":0.5}}""").status)
    }

    @Test
    fun messagesCanBeStoredPlayedAndDeleted() {
        val added = call("POST", "/api/messages", """{"text":" The gate is open. "}""")
        assertEquals(201, added.status)
        val id = json(added)["id"] as String
        assertEquals("The gate is open.", json(added)["text"])
        assertEquals(200, call("POST", "/api/messages/$id/play").status)
        assertEquals(id, backend.said.single().id)
        assertEquals(404, call("GET", "/api/messages/$id/audio").status) // a text has no recording
        assertEquals(200, call("DELETE", "/api/messages/$id").status)
        assertEquals(404, call("POST", "/api/messages/$id/play").status)

        val audio = ByteArray(200).also { "ftyp".toByteArray().copyInto(it, 4) }
        val encoded = java.util.Base64.getEncoder().encodeToString(audio)
        val voice = json(call("POST", "/api/messages", """{"name":"Come in","seconds":3,"audio":"$encoded"}"""))
        assertNull(voice["text"])
        assertEquals(200L, call("GET", "/api/messages/${voice["id"]}/audio").file!!.length())
        for (bad in listOf("""{"text":""}""", """{"audio":"%%%"}""", """{"audio":"AAAA"}""", """{"text":"${"x".repeat(301)}"}""")) {
            assertEquals(bad.take(20), 400, call("POST", "/api/messages", bad).status)
        }
        assertEquals(404, call("GET", "/api/messages/..%2F..%2Fsecret/audio").status)
    }

    @Test
    fun sayingSomethingOnceStoresNothing() {
        val before = backend.messages().size
        assertEquals(200, call("POST", "/api/say", """{"text":"Hello"}""").status)
        assertEquals("Hello", backend.said.single().text)
        assertEquals(400, call("POST", "/api/say", """{"text":"  "}""").status)
        assertEquals(before, backend.messages().size)
    }

    @Test
    fun privateVisitorFileNamesStayOutOfHistoryAndLiveAlerts() {
        val name = "visitor_12345678-1234-4abc-8def-123456789abc.m4a"
        val event = backend.eventList.single().copy(type = AlertType.MESSAGE, visitorFileName = name)
        backend.eventList = listOf(event)
        for (json in listOf(call("GET", "/api/events").body, MiniJson.stringify(event.toJsonMap()))) {
            assertTrue(json.contains("MESSAGE"))
            assertFalse(json.contains(name))
            assertFalse(json.contains("visitorFileName"))
        }
    }

    @Test
    fun aVisitorsMessageIsPlayedByItsEvent() {
        assertEquals(404, call("GET", "/api/events/7/audio").status)
        backend.visitorAudio = File.createTempFile("visitor", ".m4a").apply { deleteOnExit() }
        assertEquals("audio/mp4", call("GET", "/api/events/7/audio").contentType)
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
    fun aViewerOnAnotherNetworkSaysSo() {
        call("POST", "/api/whep", "v=0")
        assertEquals(false, backend.openedFromAway)
        val headers = mapOf("authorization" to "Bearer t", "x-perch-away" to "1")
        runBlocking { api.handle(ControlApi.Request("POST", "/api/whep", emptyMap(), headers, "v=0")) }
        assertEquals(true, backend.openedFromAway)
    }

    @Test
    fun provesThatItKnowsTheCodeWithoutGivingItAway() = runBlocking {
        val challenge = "00112233445566778899aabbccddeeff"
        val r = api.handle(ControlApi.Request("GET", "/api/hello", mapOf("challenge" to challenge)))
        assertTrue(r.body!!.contains("\"proof\":\"${com.perch.cam.away.AwayKeys("t").proof(challenge)}\""))
        assertTrue(r.body!!.contains("\"cameraId\":\"${backend.status().cameraId}\""))
        assertEquals(400, api.handle(ControlApi.Request("GET", "/api/hello", mapOf("challenge" to "x"))).status)
        assertEquals(404, ControlApi(backend) { "" }.handle(ControlApi.Request("GET", "/api/hello", mapOf("challenge" to challenge))).status)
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
            "GET" to "/api/events/7/snapshot", "GET" to "/api/clips/1/video", "GET" to "/api/events/stream", "GET" to "/api/events/7/audio",
            "GET" to "/api/messages", "POST" to "/api/messages", "POST" to "/api/messages/hello/play", "POST" to "/api/say",
            "POST" to "/api/camera", "POST" to "/api/recording"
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
    fun everySettingSurvivesTheTripToAViewerAndBack() {
        val start = PerchSettings(cameraName = "Porch")
        val changed = start.copy(
            cameraName = "Gate", recordMode = RecordMode.CONTINUOUS, motionDetectionEnabled = false, motionSensitivity = 0.4f, objectDetectionEnabled = false,
            videoQuality = com.perch.cam.data.VideoQuality.UHD, nightMode = com.perch.cam.camera.NightMode.OFF, nightLight = true, driveKeepDays = 0, driveMaxGb = 25,
            maxStorageGb = 64, alertsPeopleOnly = false, pushNotificationsEnabled = false, recordAudio = true, viewersCanHear = false, speakerVolume = 30,
            greetingEnabled = true, greetingDelaySeconds = 5, greetingMessageId = "coming", takeMessages = true
        )
        val difference = RemoteSettings.difference(start, changed)
        assertEquals("every field is in the fixture", RemoteSettings.FIELDS.map { it.name }.toSet(), difference.keys)
        val sent = RemoteSettings.parse(MiniJson.parseObject(MiniJson.stringify(difference))!!) as RemoteSettings.Parsed.Valid
        assertEquals(changed, sent.change(start))
        val read = RemoteSettings.fromJson(MiniJson.parseObject(MiniJson.stringify(RemoteSettings(changed, true, true).toJsonMap()))!!)!!
        assertEquals(changed, read.values)
        assertTrue(read.micAllowed && read.driveConnected)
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

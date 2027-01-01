package com.perch.cam.viewer

import com.perch.cam.away.AwayKeys
import com.perch.cam.away.AwayRoute
import com.perch.cam.control.ControlApi
import com.perch.cam.control.ControlServer
import com.perch.cam.control.FakeBackend
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.RecordMode
import com.perch.cam.data.ViewerAlerts
import com.perch.cam.streaming.WhepAnswer
import com.perch.cam.util.MiniJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.webrtc.PeerConnection
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import javax.net.SocketFactory

class PairingCodeTest {
    private val camera = PairedCamera("cam-1", "Haustür 🏠", 8080, "secret-token", listOf("192.168.1.5", "100.101.1.2"))

    private fun code(vararg changes: Pair<String, Any?>) = "perch1." + Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MiniJson.stringify(camera.toMap() + changes).toByteArray())

    @Test
    fun roundTripsAndSurvivesLineBreaks() {
        val code = PairingCode.encode(camera)
        assertEquals(camera, PairingCode.parse(code))
        assertEquals(camera, PairingCode.parse(" " + code.chunked(40).joinToString("\n") + "\n"))
    }

    @Test
    fun refusesAnythingIncompleteOrUnsafe() {
        val bad = listOf(
            "", "perch1.", "perch1.!!!", "https://example.com", code("v" to 2), code("id" to ""), code("token" to "short"),
            code("token" to "bad\r\nHeader: x"), code("port" to 0), code("port" to 70000), code("hosts" to emptyList<String>()),
            code("hosts" to listOf("evil.com/path?")), code("hosts" to listOf("a@b")), code("hosts" to List(9) { "10.0.0.$it" })
        )
        for (b in bad) assertNull(b, PairingCode.parse(b))
    }

    @Test
    fun theTokenIsNotInItsText() = assertFalse(camera.toString().contains("secret"))
}

/** The real client against the real server. */
class CameraClientTest {
    private val backend = FakeBackend()
    private var port = 0
    private lateinit var server: ControlServer

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        server = ControlServer(ControlApi(backend) { "secret-token" }, port).also { assertTrue(it.start()) }
    }

    @After
    fun tearDown() = server.stop()

    private fun client(vararg hosts: String = arrayOf("127.0.0.1"), id: String = "cam-1", token: String = "secret-token") =
        CameraClient(connectTimeoutMs = 500) { PairedCamera(id, "x", port, token, hosts.toList()) }

    @Test
    fun usesTheAddressThatAnswers() = runBlocking {
        val c = client("127.0.0.99", "no-such-host.invalid", "127.0.0.1")
        // 127.0.0.99 also reaches this machine on some systems, so only the result matters.
        assertEquals("Porch", c.status().name)
        assertTrue(c.url("/x")!!.endsWith(":$port/x"))
    }

    @Test
    fun refusesADifferentCameraOnTheSameAddress() = runBlocking {
        try {
            client(id = "other").status()
            fail("a different camera must not be shown")
        } catch (e: java.io.IOException) {
            assertEquals("A different camera answered", e.message)
        }
    }

    @Test
    fun reportsAWrongCode() = runBlocking {
        try {
            client(token = "wrong-token").status()
            fail()
        } catch (e: CameraHttpException) {
            assertEquals(401, e.status)
        }
    }

    @Test
    fun anOldCodeIsNotTriedUntilTheCameraBlocksThisPhone() = runBlocking {
        var token = "old-token"
        val c = CameraClient(connectTimeoutMs = 500) { PairedCamera("cam-1", "x", port, token, listOf("127.0.0.1")) }
        repeat(10) {
            try {
                if (it % 2 == 0) c.status() else c.events(0, 10)
                fail()
            } catch (e: CameraHttpException) {
                assertEquals("still says the code is old, attempt $it", 401, e.status)
            }
        }
        token = "secret-token" // scanned again
        assertEquals("Porch", c.status().name)
    }

    @Test
    fun loadsMoreEventsThanOnePage() = runBlocking {
        backend.eventList = (1200L downTo 1L).map { AlertEvent(id = it, type = AlertType.MOTION, title = "", description = "", timestamp = 1_000 + it / 2) }
        assertEquals(1200, client().events(0, 10_000).size)
    }

    @Test
    fun changesSettings() = runBlocking {
        val s = client().changeSettings(mapOf("cameraName" to "Garage", "recordMode" to "CONTINUOUS"))
        assertEquals("Garage", s.values.cameraName)
        assertEquals(RecordMode.CONTINUOUS, backend.perchSettings.recordMode)
    }

    private val home get() = PairedCamera("cam-1", "Porch", port, "secret-token", listOf("127.0.0.1"))

    private fun withLink(
        camera: PairedCamera = home, away: AwayRoute? = null,
        check: suspend (CameraListState, CameraClient) -> Unit
    ) = runBlocking {
        val state = CameraListState(CameraSnapshot(listOf(camera), AlertCameraIds(listOf(camera.id))))
        val links = CameraLinks(state.snapshots, away) { _, _ -> }
        try {
            check(state, links.forCameras().single().client)
        } finally {
            state.edit({ emptyList() }) {}
            links.forCameras()
        }
    }

    @Test fun cachedHostRejectsNewWorkButClosesOriginalSession() = withLink { state, client ->
        client.status()
        val playback = requireNotNull(client.playback(42))
        assertEquals("http://127.0.0.1:$port/api/clips/42/video", playback.url)
        assertEquals("Bearer ${home.token}", playback.headers["Authorization"])
        val session = requireNotNull(client.prepareLive().openLive("v=0 offer").second)
        state.add(home.copy(token = "replacement"), { _, _ -> }) {}
        assertNull(client.url("/x"))
        assertFalse(playback.current())
        assertNull(client.playback(42))
        assertTrue(runCatching { client.flashlight(true) }.exceptionOrNull() is CancellationException)
        assertFalse(backend.flashlight)
        client.closeLive(session)
        assertEquals(listOf("s1"), backend.closedSessions)
    }

    @Test fun savedAddressStillRequiresProofAfterDisablingService() = runBlocking {
        ServerSocket(0).use { peer ->
            peer.soTimeout = 5_000
            val original = home.copy(port = peer.localPort, hosts = listOf("localhost"), service = "https://old.invalid")
            val state = CameraListState(CameraSnapshot(listOf(original), AlertCameraIds(listOf(original.id))))
            val links = CameraLinks(state.snapshots, null, lanNetwork = {
                LanNetwork(SocketFactory.getDefault(), object : Dns {
                    override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
                }) { true }
            }) { _, _ -> }
            val access = state.snapshots.value.access.getValue(original.id)
            state.refresh(access, requireNotNull(CameraStatus.from(mapOf("cameraId" to original.id)))) {}
            val link = links.forCameras().single()
            assertNull(link.current?.service)
            val first = async(Dispatchers.IO) {
                peer.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val input = socket.getInputStream().bufferedReader()
                    val lines = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                    val response = "HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                    socket.getOutputStream().write(response.toByteArray())
                    lines
                }
            }
            try {
                assertTrue(runCatching { link.client.status() }.isFailure)
                val lines = first.await()
                assertTrue(lines.first().startsWith("GET /api/hello?challenge="))
                assertFalse(lines.any { it.startsWith("Authorization:", ignoreCase = true) })
                assertNull(link.client.playback(42))
            } finally {
                state.edit({ emptyList() }) {}
                links.forCameras()
            }
        }
    }

    @Test fun cachedRefusalAlsoBlocksVideoViewHeadersForThatCode() = runBlocking {
        var current = home
        val client = CameraClient { current }
        client.status()
        current = home.copy(token = "refused-token")
        assertEquals(401, (runCatching { client.status() }.exceptionOrNull() as CameraHttpException).status)
        assertTrue(client.url("/x") != null)
        assertTrue(client.playbackRefused)
        assertNull(client.playback(42))
        current = home
        assertFalse(client.playbackRefused)
        assertTrue(client.playback(42) != null)
    }

    @Test fun lanCleanupRequiresFreshProofForOriginalCameraAndFamilyCode() = runBlocking {
        val loopback = InetAddress.getByName("127.0.0.1")
        val dns = object : Dns {
            override fun lookup(hostname: String) = listOf(loopback)
        }
        val guest = "g" + "a".repeat(16)
        val original = home.copy(token = "$guest." + "b".repeat(32))
        // Every lookup yields a different network with the same IPs.
        var lookups = 0
        val used = mutableListOf<Int>()
        val client = CameraClient(lanNetwork = {
            val network = ++lookups
            val sockets = object : SocketFactory() {
                override fun createSocket() = Socket().also { used.add(network) }
                override fun createSocket(host: String, port: Int): Socket = error("Unexpected socket")
                override fun createSocket(host: InetAddress, port: Int): Socket = error("Unexpected socket")
                override fun createSocket(host: String, port: Int, local: InetAddress, bind: Int): Socket = error("Unexpected socket")
                override fun createSocket(host: InetAddress, port: Int, local: InetAddress, bind: Int): Socket = error("Unexpected socket")
            }
            LanNetwork(sockets, dns) { true }
        }) { error("Cleanup looked up the current pairing") }
        ServerSocket(0, 4, loopback).use { peer ->
            peer.soTimeout = 5_000
            val endpoint = URL("http://camera.invalid:${peer.localPort}/api/whep/s1")
            val session = CameraClient.LiveSession(endpoint, original, viaTunnel = false)
            val requests = async(Dispatchers.IO) {
                val challenges = mutableSetOf<String>()
                // Wrong camera, wrong proof, valid proof, then exactly one authenticated DELETE.
                repeat(4) { index ->
                    peer.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val input = socket.getInputStream().bufferedReader()
                        val line = input.readLine()
                        val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        val auth = headers.filter { it.startsWith("Authorization:", ignoreCase = true) }
                        val body = if (index < 3) {
                            assertTrue(line.startsWith("GET /api/hello?challenge="))
                            assertTrue(line.contains("&guest=$guest "))
                            assertTrue(auth.isEmpty())
                            val challenge = line.substringAfter("challenge=").substringBefore('&')
                            assertTrue(challenges.add(challenge))
                            val id = if (index == 0) "other" else original.id
                            val key = if (index == 1) "different" else original.token
                            MiniJson.stringify(mapOf("cameraId" to id, "proof" to AwayKeys(key).proof(challenge)))
                        } else {
                            assertTrue(line.startsWith("DELETE /api/whep/s1 "))
                            assertEquals(listOf("Authorization: Bearer ${original.token}"), auth)
                            "{}"
                        }
                        val response = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n$body"
                        socket.getOutputStream().write(response.toByteArray())
                    }
                }
            }
            repeat(3) { client.closeLive(session) }
            requests.await()
            assertEquals(listOf(1, 2, 3, 3), used)
        }
    }

    @Test fun lanCleanupSkipsMissingNetwork() = runBlocking {
        var checked = false
        val client = CameraClient(lanNetwork = { checked = true; null }) { home }
        val endpoint = URL("http://127.0.0.2:$port/api/whep/s1")
        client.closeLive(CameraClient.LiveSession(endpoint, home, viaTunnel = false))
        assertTrue(checked)
        assertTrue(backend.closedSessions.isEmpty())
    }

    @Test fun tunnelCleanupSkipsAReassignedPort() = runBlocking {
        val route = object : AwayRoute {
            override suspend fun connect(camera: PairedCamera): Int = error("Unexpected reconnect")
            override fun port(camera: PairedCamera) = this@CameraClientTest.port + 1
            override fun iceServers(camera: PairedCamera) = emptyList<PeerConnection.IceServer>()
        }
        val client = CameraClient(away = route) { home }
        val endpoint = URL("http://127.0.0.1:$port/api/whep/s1")
        client.closeLive(CameraClient.LiveSession(endpoint, home, viaTunnel = true))
        assertTrue(backend.closedSessions.isEmpty())
    }

    @Test fun removalDuringFinalTunnelLookupSendsNoOffer() {
        var lookup = {}
        val route = object : AwayRoute {
            override suspend fun connect(camera: PairedCamera) = this@CameraClientTest.port
            override fun port(camera: PairedCamera): Int { lookup(); return this@CameraClientTest.port }
            override fun iceServers(camera: PairedCamera) = emptyList<PeerConnection.IceServer>()
        }
        withLink(home.copy(hosts = emptyList(), service = "https://test.invalid"), route) { state, client ->
            val prepared = client.prepareLive()
            assertTrue(prepared.awayServers != null)
            lookup = { state.edit({ emptyList() }) {} }
            val error = runCatching { prepared.openLive("v=0 offer") }.exceptionOrNull()
            assertTrue(error is CancellationException)
            assertNull(backend.openedFromAway)
            assertTrue(backend.closedSessions.isEmpty())
        }
    }

    @Test fun firstTunnelOfferWorksBeforePollingButCannotFollowAReplacementPort() = runBlocking {
        var tunnelPort = port
        val tunnel = object : AwayRoute {
            override suspend fun connect(camera: PairedCamera) = tunnelPort
            override fun port(camera: PairedCamera) = tunnelPort
            override fun iceServers(camera: PairedCamera) = emptyList<PeerConnection.IceServer>()
        }
        val remote = home.copy(hosts = emptyList(), service = "https://test.invalid")
        val client = CameraClient(away = tunnel) { remote }
        val first = client.prepareLive()
        assertTrue(first.awayServers != null)
        client.closeLive(requireNotNull(first.openLive("v=0 first").second))
        assertEquals(true, backend.openedFromAway)

        backend.openedFromAway = null
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { temporary ->
            tunnelPort = temporary.localPort
            val pending = client.prepareLive()
            // The original camera is reachable again, but this offer used a different tunnel.
            tunnelPort = port
            val error = runCatching { pending.openLive("v=0 stale") }.exceptionOrNull()
            assertTrue(error is IOException)
            assertNull(backend.openedFromAway)
        }
    }

    @Test fun changingRouteDuringOfferRequiresNewCandidatesInBothDirections() = runBlocking {
        val camera = home.copy(hosts = listOf("camera.invalid"), service = "https://test.invalid")
        val dns = object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
        }
        var atHome = true
        val tunnel = object : AwayRoute {
            override suspend fun connect(camera: PairedCamera) = this@CameraClientTest.port
            override fun port(camera: PairedCamera) = this@CameraClientTest.port.takeUnless { atHome }
            override fun iceServers(camera: PairedCamera) = emptyList<PeerConnection.IceServer>()
        }
        val client = CameraClient(away = tunnel, lanNetwork = {
            if (atHome) LanNetwork(SocketFactory.getDefault(), dns) { atHome } else null
        }) { camera }
        val homeVideo = client.prepareLive()
        assertNull(homeVideo.awayServers)
        atHome = false
        val video = runCatching { homeVideo.openLive("v=0 video") }.exceptionOrNull()
        assertTrue(video is IOException)
        assertNull(backend.openedFromAway)
        val awayVideo = client.prepareLive()
        assertTrue(awayVideo.awayServers != null)
        client.closeLive(requireNotNull(awayVideo.openLive("v=0 video").second))
        assertEquals(true, backend.openedFromAway)

        backend.openedFromAway = null
        val awayTalk = client.prepareLive()
        atHome = true
        val talk = runCatching { awayTalk.openLive("v=0 audio") }.exceptionOrNull()
        assertTrue(talk is IOException)
        assertNull(backend.openedFromAway)
        val homeTalk = client.prepareLive()
        assertNull(homeTalk.awayServers)
        client.closeLive(requireNotNull(homeTalk.openLive("v=0 audio").second))
        assertEquals(false, backend.openedFromAway)
    }

    @Test fun removalDuringOfferCleansUpBeforeDiscardingAnswer() = withLink { state, client ->
        backend.openLiveResult = {
            state.edit({ emptyList() }) {}
            WhepAnswer("s1", "v=0 answer")
        }
        assertTrue(runCatching { client.prepareLive().openLive("v=0 offer") }.exceptionOrNull() is CancellationException)
        assertEquals(listOf("s1"), backend.closedSessions)
    }

    @Test fun removalDuringDiscoveryCannotStrandTheParentOrExposePlaybackHeaders() {
        var onConnect = {}
        var onPort = {}
        val route = object : AwayRoute {
            override suspend fun connect(camera: PairedCamera): Int { onConnect(); return this@CameraClientTest.port }
            override fun port(camera: PairedCamera): Int { onPort(); return this@CameraClientTest.port }
            override fun iceServers(camera: PairedCamera) = emptyList<PeerConnection.IceServer>()
        }
        val remote = home.copy(hosts = emptyList(), service = "https://test.invalid")
        withLink(remote, route) { state, client ->
            onConnect = { state.edit({ emptyList() }) {} }
            withTimeout(5_000) {
                val result = runCatching { client.status() }.exceptionOrNull()
                assertTrue(result is CancellationException && result !is TimeoutCancellationException)
            }
        }
        onConnect = {}
        withLink(remote, route) { state, client ->
            client.status()
            onPort = { state.edit({ emptyList() }) {} }
            assertNull(client.playback(42))
            assertNull(client.awayServers())
        }
    }

    @Test
    fun startsAndEndsLiveVideo() = runBlocking {
        val (answer, path) = client().prepareLive().openLive("v=0 offer")
        assertEquals("v=0 answer", answer)
        client().closeLive(path!!)
        assertEquals(listOf("s1"), backend.closedSessions)
    }
}

class AlertFilterTest {
    private fun event(id: Long, kind: EventKind, at: Long = 0, ongoing: Boolean = false, greeting: Boolean = false) =
        CameraEvent("c", id, kind, "", "", at, false, ClipState.NONE, null, 0, false, null, ongoing, greeting)

    @Test
    fun theChoiceDecidesWhatIsShown() {
        fun shown(choice: ViewerAlerts) = EventKind.entries.filter { AlertFilter.wants(event(1, it), choice) }
        assertEquals(EventKind.entries.toList(), shown(ViewerAlerts.ALL))
        assertEquals(listOf(EventKind.PERSON, EventKind.MESSAGE, EventKind.SYSTEM), shown(ViewerAlerts.PEOPLE))
        assertEquals(emptyList<EventKind>(), shown(ViewerAlerts.OFF))
    }

    @Test
    fun theSameVisitAndPerchsOwnGreetingAreNoNews() {
        assertEquals(false, AlertFilter.wants(event(1, EventKind.PERSON, ongoing = true), ViewerAlerts.ALL))
        assertEquals(false, AlertFilter.wants(event(1, EventKind.SYSTEM, greeting = true), ViewerAlerts.ALL))
    }

    @Test
    fun afterAPauseOnlyNewAndRecentEventsAreShown() {
        val now = 100 * 3_600_000L
        val events = listOf(event(9, EventKind.PERSON, now - 1_000), event(8, EventKind.PERSON, now - 7 * 3_600_000L), event(7, EventKind.PERSON, now - 2_000), event(10, EventKind.MOTION, now))
        assertEquals(listOf(9L, 10L), AlertFilter.missed(events, lastId = 7, ViewerAlerts.ALL, now).map { it.id })
    }
}

class DayTest {
    private val zone = ZoneId.of("America/New_York")
    private fun event(at: Long, kind: EventKind) =
        CameraEvent("c", at, kind, "", "", at, false, ClipState.NONE, null, 0, false, null)

    @Test
    fun daysFollowTheClockChange() {
        val hour = 3_600_000L
        fun length(d: LocalDate) = Day(d, zone).let { (it.to - it.from) / hour }
        assertEquals(24, length(LocalDate.of(2026, 12, 22)))
        assertEquals(23, length(LocalDate.of(2026, 3, 8)))
        assertEquals(25, length(LocalDate.of(2026, 11, 1)))
    }

    @Test
    fun bucketsByLocalHourAndLeavesOtherDaysOut() {
        val day = Day(LocalDate.of(2026, 12, 22), zone)
        val h = 3_600_000L
        val hours = day.hours(
            listOf(
                event(day.from, EventKind.MOTION), event(day.from + 18 * h, EventKind.PERSON), event(day.from + 18 * h + 1, EventKind.MOTION),
                event(day.to, EventKind.PERSON), event(day.from - 1, EventKind.PERSON), event(day.from + 5 * h, EventKind.SYSTEM)
            )
        )
        assertEquals(Day.Hour(1, false), hours[0])
        assertEquals(Day.Hour(2, true), hours[18])
        assertEquals(3, hours.sumOf { it.events })
    }
}

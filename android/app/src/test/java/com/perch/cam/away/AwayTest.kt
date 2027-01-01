package com.perch.cam.away

import com.perch.cam.control.ControlApi
import com.perch.cam.control.ControlServer
import com.perch.cam.control.FakeBackend
import com.perch.cam.util.MiniJson
import com.perch.cam.viewer.CameraClient
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.PairedCamera
import com.perch.cam.viewer.PairingCode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.webrtc.PeerConnection
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread

class AwayKeysTest {
    private val v = MiniJson.parseObject(File("../../service/test-vectors.json").readText())!!
    private fun value(name: String) = v[name] as String
    private val nonce = value("nonce").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val keys = AwayKeys(value("token"))

    @Test
    fun makesTheSameKeysAsTheWebViewer() {
        assertEquals(value("auth"), keys.auth)
        assertEquals(value("room"), keys.room)
        assertEquals(value("offer"), keys.sealOffer(value("sdp"), nonce))
        assertEquals(value("answer"), keys.sealAnswer(value("sdp"), value("offer"), nonce))
        assertEquals(value("proof"), keys.proof(value("challenge")))
    }

    @Test
    fun opensOnlyWhatWasMadeForIt() {
        val offer = keys.sealOffer("v=0 offer")
        assertNotEquals(offer, keys.sealOffer("v=0 offer"))
        assertEquals("v=0 offer", keys.openOffer(offer))
        assertNull("another code", AwayKeys("another-code").openOffer(offer))
        assertNull("changed", keys.openOffer(offer.dropLast(2) + if (offer.endsWith("AA")) "BB" else "AA"))
        assertNull("sent back as an answer", keys.openAnswer(offer, offer))
        for (junk in listOf("", "AAAA", "%%%", "A".repeat(200))) assertNull(keys.openOffer(junk))

        val answer = keys.sealAnswer("v=0 answer", offer)
        assertEquals("v=0 answer", keys.openAnswer(answer, offer))
        assertNull("the answer to another offer", keys.openAnswer(answer, keys.sealOffer("v=0 offer")))
    }

    @Test
    fun acceptsOnlySafeServiceAddresses() {
        for (good in listOf("https://perch.example.com", "https://perch.example.com:8443", "http://10.0.2.2:8787", "http://localhost:8787")) {
            assertEquals(good, ServiceAddress.clean("$good/"))
        }
        for (bad in listOf(null, "", "http://example.com", "https://a@b", "https://a/b", "https://a?b", "ftp://a", "https://", "http://localhost.evil.com")) {
            assertNull(bad, ServiceAddress.clean(bad))
        }
    }
}

class AwayPairingTest {
    private val camera = PairedCamera("cam-1", "Porch", 8080, "secret-token", listOf("192.168.1.5"), "https://perch.example.com")

    @Test
    fun theCodeCarriesTheService() {
        assertEquals(camera, PairingCode.parse(PairingCode.encode(camera)))
        val mobile = camera.copy(hosts = emptyList())
        assertEquals("a camera without Wi-Fi", mobile, PairingCode.parse(PairingCode.encode(mobile)))
        assertNull("an unsafe address is dropped", PairingCode.parse(PairingCode.encode(camera.copy(service = "http://example.com")))!!.service)
    }
}

/** The real client and the real server, with a tunnel that leads straight to it. */
class AwayClientTest {
    private var port = 0
    private lateinit var server: ControlServer

    private inner class Route(var works: Boolean = true) : AwayRoute {
        var connects = 0
        override suspend fun connect(camera: PairedCamera): Int {
            connects++
            if (!works) throw IOException("The camera is not connected to the service")
            return port
        }
        override fun port(camera: PairedCamera) = port.takeIf { works && connects > 0 }
        override fun iceServers(camera: PairedCamera) = emptyList<PeerConnection.IceServer>()
    }

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        server = ControlServer(ControlApi(FakeBackend()) { "secret-token" }, port).also { assertTrue(it.start()) }
    }

    @After
    fun tearDown() = server.stop()

    private fun client(route: Route, hosts: List<String>, token: String = "secret-token", at: Int = port) =
        CameraClient(connectTimeoutMs = 500, away = route) { PairedCamera("cam-1", "x", at, token, hosts, "https://perch.example.com") }

    @Test
    fun staysDirectAtHome() = runBlocking {
        val route = Route()
        val c = client(route, listOf("127.0.0.1"))
        val online = c.linkStatus()
        assertEquals("Porch", online.status.name)
        assertFalse(online.remote)
        assertNull(c.awayServers())
        assertEquals(0, route.connects)
    }

    @Test
    fun goesThroughTheTunnelWhenNoAddressAnswers() = runBlocking {
        val route = Route()
        val nobody = ServerSocket(0).use { it.localPort }
        for (hosts in listOf(listOf("127.0.0.1"), emptyList())) {
            val c = client(route, hosts, at = nobody)
            val online = c.linkStatus()
            assertEquals("Porch", online.status.name)
            assertTrue(online.remote)
            assertNotNull(c.awayServers())
            assertTrue(c.url("/x")!!.endsWith(":$port/x"))
        }
    }

    @Test
    fun findsTheCameraAgainAfterTheTunnelClosed() = runBlocking {
        val route = Route()
        val c = client(route, emptyList())
        c.status()
        route.works = false
        try { c.events(0, 10); fail() } catch (_: IOException) { }
        route.works = true
        assertEquals(1, c.events(0, 10).size)
    }

    @Test
    fun aStrangerOnASavedAddressNeverGetsTheCode() = runBlocking {
        val heard = StringBuilder()
        ServerSocket(0).use { stranger ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) stranger.accept().use { s ->
                        val input = s.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                        synchronized(heard) { heard.append(head) }
                        val body = """{"proof":"${"0".repeat(64)}","cameraId":"cam-1"}"""
                        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                    }
                }
            }
            val c = client(Route(), listOf("127.0.0.1"), at = stranger.localPort)
            assertEquals("the tunnel still finds the real one", "Porch", c.status().name)
        }
        assertTrue(heard.contains("GET /api/hello?challenge="))
        assertFalse(heard.contains("secret-token") || heard.contains("uthorization"))
    }

    @Test
    fun saysThatTheCodeIsOld() = runBlocking {
        try {
            client(Route(works = false), listOf("127.0.0.1"), token = "old-token").status()
            fail()
        } catch (e: CameraHttpException) {
            assertEquals(401, e.status)
        }
    }

    @Test
    fun wrongCodesFromATunnelLockNobodyOut() = runBlocking {
        repeat(8) { i ->
            try {
                CameraClient(connectTimeoutMs = 500) { PairedCamera("cam-1", "x", port, "old-token-$i", listOf("127.0.0.1")) }.status()
                fail()
            } catch (_: CameraHttpException) { }
        }
        assertEquals("Porch", client(Route(), emptyList()).status().name)
    }
}

class OfferMemoryTest {
    @Test
    fun anOfferStartsWorkOnlyOnce() {
        val memory = OfferMemory<String>(size = 3)
        assertTrue(memory.isNew("a", "first"))
        assertFalse(memory.isNew("a", "other"))
        assertEquals("first", memory.current("a"))
        assertTrue(memory.change("a", "first", "second"))
        assertFalse("only one repeat may take over", memory.change("a", "first", "third"))
        assertTrue(memory.change("a", "second", null))
        assertFalse(memory.isNew("a", "again"))
        assertNull(memory.current("a"))

        for (next in listOf("b", "c", "d")) assertTrue(memory.isNew(next, next))
        assertFalse("still remembered", memory.isNew("b", "again"))
        assertFalse("a late change does not bring an old offer back", memory.change("a", "second", "late"))
    }

    @Test
    fun oneBadServerAddressDoesNotSpoilTheList() {
        fun urls(vararg list: String) = ServiceSocket.iceServers(mapOf("ice" to listOf(mapOf("urls" to list.toList(), "username" to "u", "credential" to "c")))).flatMap { it.urls }
        assertEquals(listOf("stun:a.example:3478"), urls("garbage", "stun:a.example:3478", "http://b", "turn:"))
        assertTrue(urls("garbage").isEmpty())
        val noPassword = mapOf("ice" to listOf(mapOf("urls" to listOf("turn:a.example:3478", "stun:a.example:3478"), "username" to "u")))
        assertEquals(listOf("stun:a.example:3478"), ServiceSocket.iceServers(noPassword).flatMap { it.urls })
        assertEquals(2, urls("turns:a.example:443?transport=tcp", "turn:10.0.2.2:3478?transport=udp").size)
    }
}

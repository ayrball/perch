package com.perch.cam.viewer

import com.perch.cam.away.AwayKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory

/** Both simulated networks return the very same IP, camera port and status. */
class LanRouteTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val token = "test-only-code"
    private val dnsLookups = CopyOnWriteArrayList<String>()
    private val sockets = CopyOnWriteArrayList<String>()
    private val networks = AlertNetwork("A")
    @Volatile private var active: String? = "A"
    @Volatile private var switchOnSocket = false

    private fun network(): LanNetwork? {
        val name = active ?: return null
        val generation = networks.generation
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                assertEquals("camera.invalid", hostname)
                dnsLookups.add(name)
                return listOf(local)
            }
        }
        val factory = object : SocketFactory() {
            override fun createSocket(): Socket {
                sockets.add(name)
                if (switchOnSocket) active = "B"
                return Socket()
            }
            override fun createSocket(h: String, p: Int): Socket = error("Unexpected socket")
            override fun createSocket(h: InetAddress, p: Int): Socket = error("Unexpected socket")
            override fun createSocket(h: String, p: Int, l: InetAddress, b: Int): Socket = error("Unexpected socket")
            override fun createSocket(h: InetAddress, p: Int, l: InetAddress, b: Int): Socket = error("Unexpected socket")
        }
        return LanNetwork(factory, dns) { active == name && networks.generation == generation }
    }

    private fun simulate(
        vararg steps: String, host: String = "camera.invalid", check: suspend (CameraClient) -> Unit
    ) = runBlocking {
        ServerSocket(0, 4, local).use { server ->
            server.soTimeout = 5_000
            val client = CameraClient(lanNetwork = ::network) {
                PairedCamera("cam-1", "Door", server.localPort, token, listOf(host))
            }
            val peer = launch(Dispatchers.IO) {
                val challenges = mutableSetOf<String>()
                for (step in steps) server.accept().use connection@{ socket ->
                    socket.soTimeout = 3_000
                    val input = socket.getInputStream().bufferedReader()
                    val first = input.readLine()
                    if (step == "no bytes") {
                        assertNull(first)
                        return@connection
                    }
                    val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                    val auth = headers.filter { it.startsWith("Authorization:", true) }
                    val size = headers.firstOrNull { it.startsWith("Content-Length:", true) }
                        ?.substringAfter(':')?.trim()?.toInt() ?: 0
                    repeat(size) { assertTrue(input.read() >= 0) }
                    val path = step.substringBefore(' ')
                    val body = if (path == "hello") {
                        assertTrue(first.startsWith("GET /api/hello?challenge="))
                        assertTrue(auth.isEmpty())
                        val challenge = first.substringAfter("challenge=").substringBefore(' ')
                        assertTrue(challenges.add(challenge))
                        val key = if (step == "hello stranger") "another-code" else token
                        val proof = AwayKeys(key).proof(challenge)
                        """{"cameraId":"cam-1","proof":"$proof"}"""
                    } else {
                        assertEquals("/api/$path", first.split(' ')[1])
                        assertEquals(listOf("Authorization: Bearer $token"), auth)
                        when (path) {
                            "status" -> if (step == "status live") """{"cameraId":"cam-1","access":"live"}"""
                                else """{"cameraId":"cam-1"}"""
                            "events/stream" -> ":\n"
                            "whep" -> "answer"
                            "clips/42/video" -> "clip"
                            else -> "{}"
                        }
                    }
                    if (step.endsWith(" drop")) return@connection
                    if (step.endsWith(" switch")) active = "B"
                    val head = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n"
                    socket.getOutputStream().write((head + body).toByteArray())
                }
            }
            check(client)
            peer.join()
            assertEquals(dnsLookups, sockets)
            assertEquals(if (host == "127.0.0.1") 0 else steps.size, sockets.size)
        }
    }

    @Test fun sameIpNeedsFreshProofButSameNetworkSharesOneProofAcrossRequests() = simulate(
        "hello", "status", "status", "flashlight", "hello", "status", "whep", "clips/42/video",
        "status", "events/stream"
    ) { client ->
        client.status()
        val old = requireNotNull(client.playback(42))
        assertTrue(old.headers.isEmpty())
        client.status()
        client.flashlight(true)
        assertTrue(old.current())
        active = "B" // The callback has not run yet.
        assertEquals("answer", client.prepareLive().openLive("offer").first)
        assertFalse(old.current())
        assertEquals(old.url, client.playback(42)?.url)
        val out = ByteArrayOutputStream()
        client.downloadClip(42, out)
        assertEquals("clip", out.toString("UTF-8"))
        var healthy = false
        client.watchEvents({}, {}, { healthy = true })
        assertTrue(healthy)
        assertEquals(List(4) { "A" } + List(6) { "B" }, sockets)
    }

    @Test fun firstOfferDiscoversItsNetworkAndNeverMovesToAnotherLanWithTheSameIp() = simulate(
        "hello", "status", "whep", "hello", "status", "whep"
    ) { client ->
        // No separate status call before gathering. Both media types use this API.
        val first = client.prepareLive()
        assertNull(first.awayServers)
        assertEquals("answer", first.openLive("first video").first)
        val video = client.prepareLive()
        val talk = client.prepareLive()
        active = "B"
        // No status poll yet. Sending an old offer must not even start rediscovery.
        assertTrue(runCatching { video.openLive("video from A") }.exceptionOrNull() is IOException)
        assertEquals(listOf("A", "A", "A"), sockets)
        // Now the polling link has published a valid route with exactly the same address.
        client.status()
        assertTrue(runCatching { talk.openLive("audio from A") }.exceptionOrNull() is IOException)
        assertEquals(listOf("A", "A", "A", "B", "B"), sockets)
        val fresh = client.prepareLive()
        assertNull(fresh.awayServers)
        assertEquals("answer", fresh.openLive("audio from B").first)
        assertEquals(listOf("A", "A", "A", "B", "B", "B"), sockets)
    }

    @Test fun eachEntryPointChecksTheCachedRouteWithoutWaitingForAnAlertReset() = simulate(
        "hello", "status", "hello", "status", "hello", "status", "flashlight",
        "hello", "status", "clips/42/video", "hello", "status", "events/stream"
    ) { client ->
        client.status()
        active = "B"
        client.status()
        active = "A"
        client.flashlight(true)
        active = "B"
        client.downloadClip(42, ByteArrayOutputStream())
        active = "A"
        client.watchEvents({}, {})
        assertEquals(listOf("A", "A", "B", "B", "A", "A", "A", "B", "B", "B", "A", "A", "A"), sockets)
    }

    @Test fun strangerGetsOnlyHelloAndTheRealCameraCanRecover() = simulate(
        "hello", "status", "hello stranger", "hello stranger", "hello stranger", "hello stranger",
        "hello stranger", "hello", "status", "flashlight"
    ) { client ->
        client.status()
        active = "B"
        assertNull(client.playback(42))
        assertNull(client.url("/api/status"))
        suspend fun refused(action: suspend () -> Unit) {
            assertTrue(runCatching { action() }.exceptionOrNull() is CameraHttpException)
        }
        refused { client.status() }
        refused { client.flashlight(true) }
        refused { client.prepareLive().openLive("offer") }
        refused { client.downloadClip(42, ByteArrayOutputStream()) }
        refused { client.watchEvents({}, {}) }
        active = "A"
        client.flashlight(false)
        assertTrue(requireNotNull(client.playback(42)).current())
    }

    @Test fun playingClipSurvivesLostPollAndReproofButNotRevocation() = simulate(
        "hello", "status", "status drop", "hello drop",
        "hello", "status", "clips/42/video", "status drop", "hello stranger", "hello", "status"
    ) { client ->
        client.status()
        val playing = requireNotNull(client.playback(42))
        playing.withSource { source, _ ->
            assertTrue(runCatching { client.status() }.exceptionOrNull() is IOException)
            assertNull(client.playback(42))
            assertTrue(playing.current())
            // The existing player may seek, but it must prove the route again before sending the code.
            val url = URL(source)
            Socket(local, url.port).use { player ->
                player.soTimeout = 5_000
                player.getOutputStream().write("GET ${url.path} HTTP/1.1\r\nRange: bytes=0-\r\n\r\n".toByteArray())
                assertEquals("clip", player.getInputStream().bufferedReader().readText().substringAfter("\r\n\r\n"))
            }
            assertTrue(playing.current())
            val error = runCatching { client.status() }.exceptionOrNull()
            assertTrue(error is CameraHttpException && error.status == 401)
            assertFalse(playing.current())
            client.status()
            assertTrue(requireNotNull(client.playback(42)).current())
            assertFalse(playing.current())
        }
    }

    @Test fun sameNetworkRediscoveryCannotKeepPlaybackAfterClipAccessIsRemoved() = simulate(
        "hello", "status", "status drop", "hello", "status live", "status"
    ) { client ->
        client.status()
        val playing = requireNotNull(client.playback(42))
        assertEquals("live", client.status().access)
        assertFalse(playing.current())
        assertNull(client.playback(42))
        client.status()
        assertTrue(requireNotNull(client.playback(42)).current())
        assertFalse(playing.current())
    }

    @Test fun fifthSeekCancelsOldestStalledTransferBeforeReadingMore() = runBlocking {
        val started = List(4) { CompletableDeferred<Unit>() }
        val stopped = CopyOnWriteArrayList<Int>()
        val request: ClipRequest = { range, send ->
            val index = requireNotNull(range).substringAfter('=').substringBefore('-').toInt()
            if (index < 4) {
                try {
                    started[index].complete(Unit)
                    awaitCancellation() // Camera has not returned headers yet.
                } finally {
                    stopped.add(index)
                }
            } else {
                assertEquals(listOf(0), stopped.toList())
                Response.Builder().request(Request.Builder().url("http://camera.invalid/").build())
                    .protocol(Protocol.HTTP_1_1).code(206).message("Partial Content")
                    .header("Content-Range", "bytes 4-7/8").body("tail".toResponseBody())
                    .build().use(send)
            }
        }
        withTimeout(8_000) {
            withClipRelay(request) { source ->
                val url = URL(source)
                fun seek(index: Int) = Socket(local, url.port).apply {
                    soTimeout = 3_000
                    val get = "GET ${url.path} HTTP/1.1\r\nRange: bytes=$index-\r\n\r\n"
                    getOutputStream().write(get.toByteArray())
                }
                repeat(4) { index ->
                    seek(index).use { started[index].await() }
                }
                // An unrelated local request cannot evict a transfer.
                Socket(local, url.port).use { socket ->
                    socket.soTimeout = 3_000
                    socket.getOutputStream().write("GET /wrong HTTP/1.1\r\n".toByteArray())
                    assertEquals(-1, socket.getInputStream().read())
                }
                assertTrue(stopped.isEmpty())
                seek(4).use { socket ->
                    val reply = socket.getInputStream().bufferedReader().readText()
                    assertTrue(reply.startsWith("HTTP/1.1 206"))
                    assertEquals("tail", reply.substringAfter("\r\n\r\n"))
                }
            }
        }
        assertEquals(listOf(0, 1, 2, 3), stopped.sorted())
    }

    @Test fun switchDuringProofNeverSendsStatusWithThatProof() = simulate(
        "hello switch", "hello", "status"
    ) { client ->
        assertTrue(runCatching { client.status() }.exceptionOrNull() is IOException)
        assertNull(client.playback(42))
        client.status()
        assertEquals(listOf("A", "B", "B"), sockets)
    }

    @Test fun switchDuringStatusPreventsPublication() = simulate(
        "hello", "status switch", "hello", "status"
    ) { client ->
        assertTrue(runCatching { client.status() }.exceptionOrNull() is IOException)
        assertNull(client.url("/api/status"))
        assertNull(client.playback(42))
        client.status()
        assertEquals(listOf("A", "A", "B", "B"), sockets)
    }

    @Test fun switchAfterSocketSelectionBlocksTheWrite() = simulate(
        "hello", "status", "no bytes", "hello", "status", "flashlight"
    ) { client ->
        client.status()
        switchOnSocket = true
        assertTrue(runCatching { client.flashlight(true) }.exceptionOrNull() is IOException)
        switchOnSocket = false
        client.flashlight(false)
    }

    @Test fun missingNetworkAndFastReturnBothExpirePlayback() = simulate(
        "hello", "status", "hello", "status", "hello", "status"
    ) { client ->
        client.status()
        val first = requireNotNull(client.playback(42))
        active = null
        assertTrue(runCatching { client.status() }.exceptionOrNull() is IOException)
        assertTrue(runCatching { client.flashlight(true) }.exceptionOrNull() is IOException)
        assertNull(client.playback(42))
        active = "A"
        client.status()
        assertFalse(first.current())
        val second = requireNotNull(client.playback(42))
        networks.available("B")
        networks.available("A")
        assertFalse(second.current())
        client.status()
        assertTrue(requireNotNull(client.playback(42)).current())
    }

    @Test fun selfNeedsNeitherNetworkNorHello() = simulate(
        "status", "flashlight", host = "127.0.0.1"
    ) { client ->
        active = null
        client.status()
        client.flashlight(true)
        assertEquals("Bearer $token", client.playback(42)?.headers?.get("Authorization"))
        assertTrue(sockets.isEmpty())
    }
}

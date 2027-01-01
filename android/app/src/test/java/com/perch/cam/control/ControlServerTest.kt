package com.perch.cam.control

import com.perch.cam.util.MiniJson
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL

/** Exercises the real socket server end to end on a loopback port. */
class ControlServerTest {

    private val token = "test-token"
    private val backend = FakeBackend()
    @Volatile private var guests = emptyList<FamilyCode>()
    private var now = 1_000L
    private lateinit var server: ControlServer
    private var port = 0

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        server = ControlServer(
            ControlApi(backend, guests = { guests }) { token },
            port,
            AuthThrottle(maxFailures = 3, windowMs = 60_000),
            clock = { now },
            pages = { path -> if (path == "/") PageAsset("<html>".toByteArray(), "text/html") else null },
            uncountedPeer = null
        )
        assertTrue(server.start())
    }

    @After
    fun tearDown() = server.stop()

    private fun request(
        method: String,
        path: String,
        body: String? = null,
        auth: String? = "Bearer $token"
    ): Pair<Int, HttpURLConnection> {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        auth?.let { conn.setRequestProperty("Authorization", it) }
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        return conn.responseCode to conn
    }

    private fun HttpURLConnection.text() =
        (if (responseCode >= 400) errorStream else inputStream).bufferedReader().use { it.readText() }

    private fun alerts(code: String): java.io.BufferedReader {
        val (status, connection) = request("GET", "/api/events/stream", auth = "Bearer $code")
        assertEquals(200, status)
        return connection.inputStream.bufferedReader()
    }

    @Test
    fun announceRejectsRevokedViewerBeforeDropViewersRuns() {
        val revoked = FamilyCode.create("Pat", true)
        val sibling = FamilyCode.create("Sam", true)
        guests = listOf(revoked, sibling)
        alerts(revoked.token).use { removed ->
            alerts(sibling.token).use { retained ->
                guests = listOf(sibling)
                // The IO callback can run before the main thread calls dropViewers().
                server.announce("first")
                assertEquals("data: first", retained.readLine())
                assertNull(removed.readLine())
            }
        }
    }

    @Test
    fun revocationAndLossOfClipsOnlyEndTheAffectedAlertStreams() {
        val revoked = FamilyCode.create("Pat", true)
        val sibling = FamilyCode.create("Sam", true)
        guests = listOf(revoked, sibling)
        alerts(token).use { owner ->
            alerts(sibling.token).use { retained ->
                alerts(revoked.token).use { removed ->
                    guests = listOf(sibling)
                    server.dropViewers()
                    server.announce("first")
                    assertNull(removed.readLine())
                    assertEquals("data: first", retained.readLine())
                    assertEquals("data: first", owner.readLine())
                    assertEquals("", retained.readLine())
                    assertEquals("", owner.readLine())
                }

                guests = listOf(FamilyCode(sibling.token, sibling.name, false))
                server.dropViewers()
                server.announce("second")
                assertNull(retained.readLine())
                assertEquals("data: second", owner.readLine())
                assertEquals(403, request("GET", "/api/events/stream", auth = "Bearer ${sibling.token}").first)
            }
            server.stop()
            assertEquals("", owner.readLine())
            assertNull(owner.readLine())
        }
    }

    @Test
    fun servesStatusToAuthorizedClients() {
        val (code, conn) = request("GET", "/api/status")
        assertEquals(200, code)
        assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
        val status = MiniJson.parseObject(conn.text())!!
        assertEquals("Test Phone", status["deviceName"])
    }

    @Test
    fun appliesActionsFromPostBodies() {
        val (code, _) = request("POST", "/api/flashlight", """{"on":true}""")
        assertEquals(200, code)
        assertTrue(backend.flashlight)
    }

    @Test
    fun unauthorizedResponsesStillCarryCorsHeadersSoBrowsersSeeThe401() {
        val (code, conn) = request("GET", "/api/status", auth = null)
        assertEquals(401, code)
        assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
    }

    @Test
    fun answersCorsPreflightWithoutCredentials() {
        val (code, conn) = request("OPTIONS", "/api/flashlight", auth = null)
        assertEquals(204, code)
        assertTrue(conn.getHeaderField("Access-Control-Allow-Headers").contains("Authorization"))
        assertEquals("true", conn.getHeaderField("Access-Control-Allow-Private-Network"))
    }

    @Test
    fun locksOutAnAddressAfterRepeatedBadTokens() {
        repeat(3) { assertEquals(401, request("GET", "/api/status", auth = "Bearer wrong").first) }
        // Even the right token is refused while locked out...
        assertEquals(429, request("GET", "/api/status").first)
        // ...and allowed again once the window has passed.
        now += 61_000
        assertEquals(200, request("GET", "/api/status").first)
    }

    @Test
    fun rejectsOversizedBodiesAndChunkedUploads() {
        Socket("127.0.0.1", port).use { s ->
            val big = "x".repeat(10_000)
            s.getOutputStream().write(
                ("POST /api/siren HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\n" +
                    "Content-Length: ${big.length}\r\n\r\n$big").toByteArray()
            )
            assertTrue(String(s.getInputStream().readBytes()).startsWith("HTTP/1.1 413"))
        }
        Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write(
                ("POST /api/siren HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n").toByteArray()
            )
            assertTrue(String(s.getInputStream().readBytes()).startsWith("HTTP/1.1 400"))
        }
    }

    @Test
    fun survivesGarbageAndKeepsServing() {
        Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write("\u0000\u0001 not http at all\r\n\r\n".toByteArray())
            val reply = String(s.getInputStream().readBytes())
            assertTrue(reply.startsWith("HTTP/1.1 400"))
        }
        assertEquals(200, request("GET", "/api/status").first)
    }

    @Test
    fun clientsDribblingBytesCannotMonopoliseTheServer() {
        // Reconfigure with a short total deadline so the test is quick.
        server.stop()
        server = ControlServer(ControlApi(backend) { token }, port, requestDeadlineMs = 800)
        assertTrue(server.start())

        // More slow clients than worker threads, each sending one header byte every 200 ms.
        val slow = List(6) {
            Socket("127.0.0.1", port).also { s ->
                Thread {
                    runCatching {
                        s.getOutputStream().apply { write("GET /api/status HTTP/1.1\r\nX".toByteArray()); flush() }
                        repeat(50) { Thread.sleep(200); s.getOutputStream().write('a'.code); s.getOutputStream().flush() }
                    }
                }.apply { isDaemon = true }.start()
            }
        }
        try {
            Thread.sleep(300)
            val started = System.currentTimeMillis()
            assertEquals("a normal request must still be served promptly", 200, request("GET", "/api/status").first)
            assertTrue("took ${System.currentTimeMillis() - started} ms", System.currentTimeMillis() - started < 3_000)

            // The dribblers are cut off once the deadline passes. The 408 gets lost when a byte
            // arrives after the server closed: then the connection is reset.
            val reply = try {
                slow[0].also { it.soTimeout = 5_000 }.getInputStream().readBytes().decodeToString()
            } catch (e: java.net.SocketTimeoutException) {
                throw AssertionError("still connected after the deadline", e)
            } catch (_: java.net.SocketException) {
                null
            }
            assertTrue("expected 408, got: ${reply?.take(40)}", reply == null || reply.startsWith("HTTP/1.1 408"))
        } finally {
            slow.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun servesSeveralClientsConcurrently() {
        val results = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val threads = List(4) {
            Thread { results.add(request("GET", "/api/status").first) }.also { it.start() }
        }
        threads.forEach { it.join(5_000) }
        assertEquals(listOf(200, 200, 200, 200), results.toList())
    }

    @Test
    fun stopsListening() {
        server.stop()
        assertNotNull(runCatching { Socket("127.0.0.1", port).close() }.exceptionOrNull())
    }

    private fun serveClip(bytes: ByteArray): java.io.File {
        val file = java.io.File.createTempFile("perch", ".mp4").apply { deleteOnExit(); writeBytes(bytes) }
        backend.clipList = listOf(
            com.perch.cam.data.RecordingItem(id = 1, filePath = file.path, fileName = "c", durationSeconds = 1, fileSizeBytes = bytes.size.toLong())
        )
        return file
    }

    private fun clip(range: String?): HttpURLConnection {
        val conn = URL("http://127.0.0.1:$port/api/clips/1/video").openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer $token")
        range?.let { conn.setRequestProperty("Range", it) }
        return conn
    }

    @Test
    fun clipsAreSentWholeOrInParts() {
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        serveClip(bytes)
        clip(null).let {
            assertEquals(200, it.responseCode)
            assertEquals("video/mp4", it.contentType)
            org.junit.Assert.assertArrayEquals(bytes, it.inputStream.readBytes())
        }
        clip("bytes=100000-100009").let {
            assertEquals(206, it.responseCode)
            assertEquals("bytes 100000-100009/300000", it.getHeaderField("Content-Range"))
            org.junit.Assert.assertArrayEquals(bytes.copyOfRange(100_000, 100_010), it.inputStream.readBytes())
        }
        assertEquals(416, clip("bytes=300000-").responseCode)
    }

    @Test
    fun slowDownloadsDoNotBlockTheApi() {
        serveClip(ByteArray(20_000_000))
        val slow = List(8) {
            Socket("127.0.0.1", port).apply {
                getOutputStream().write("GET /api/clips/1/video HTTP/1.1\r\nAuthorization: Bearer $token\r\n\r\n".toByteArray())
            }
        }
        Thread.sleep(300)
        assertEquals(200, request("GET", "/api/status").first)
        slow.forEach { it.close() }
    }

    @Test
    fun theViewerPageLoadsWithoutATokenButNothingElseDoes() {
        val (status, conn) = request("GET", "/", auth = null)
        assertEquals(200, status)
        assertEquals("<html>", conn.text())
        assertEquals(404, request("GET", "/../secrets", auth = null).first)
        assertEquals(401, request("GET", "/api/status", auth = null).first)
    }

    @Test
    fun onlyTheLiveOfferMayBeLarge() {
        val big = "v=0" + "x".repeat(20_000)
        assertEquals(201, request("POST", "/api/whep", big).first)
        assertEquals(413, request("POST", "/api/siren", big).first)
    }
}

package com.perch.cam.control

import com.perch.cam.data.RecordingItem
import com.perch.cam.viewer.CameraClient
import com.perch.cam.viewer.ClipState
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.PairedCamera
import com.perch.cam.viewer.PairingCode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

/** Real viewer clients and loopback HTTP. Only the camera hardware and settings store are fake. */
class FamilySharingTest {
    private val owner = "test-owner-code"
    private val guest = FamilyCode.create("Pat", true)
    private val other = FamilyCode.create("Sam", true)
    private val live = FamilyCode.create("Kim", false)
    @Volatile private var grants = listOf(guest, other, live)
    @Volatile private var duringLookup: () -> Unit = {}
    private val port = ServerSocket(0).use { it.localPort }
    private val fake = FakeBackend()
    private lateinit var server: ControlServer

    @Before fun start() {
        val backend = object : ControlBackend by fake {
            override suspend fun clip(id: Long): RecordingItem? {
                val item = fake.clip(id)
                duringLookup()
                return item
            }
            override fun revokeFamily(id: String): Boolean {
                if (grants.none { it.id == id }) return false
                grants = grants.filterNot { it.id == id }
                server.dropViewers()
                return true
            }
        }
        server = ControlServer(ControlApi(backend, guests = { grants }) { owner }, port)
        assertTrue(server.start())
    }

    @After fun stop() = server.stop()

    private fun pair(code: String): CameraClient {
        // Including a service exercises the proof step. No tunnel or external connection is used.
        val camera = PairedCamera("cam-1", "Porch", port, code, listOf("127.0.0.1"), "https://example.invalid")
        val paired = requireNotNull(PairingCode.parse(PairingCode.encode(camera)))
        return CameraClient { paired }
    }

    @Test fun familyViewerLosesAccessWhenTheOwnerRevokesItsCode() = runBlocking {
        val viewer = pair(guest.token)
        val ownerClient = pair(owner)
        assertEquals("clips", viewer.status().access)
        assertFalse(viewer.status().canHear)
        assertEquals("live", pair(live.token).status().access)
        val code = ownerClient.family().codes.single { it.name == guest.name }
        assertTrue(code.clips)
        ownerClient.revoke(code.id)
        assertEquals(2, ownerClient.family().codes.size)
        assertEquals("clips", pair(other.token).status().access)
        val error = runCatching { viewer.status() }.exceptionOrNull()
        assertEquals(401, (error as CameraHttpException).status)
    }

    @Test fun familyStillPlaysLocalVideoWithoutSeeingTheOwnersBackup() = runBlocking {
        val file = File.createTempFile("perch-sharing", ".mp4").apply {
            deleteOnExit()
            writeText("shared video")
        }
        val clip = RecordingItem(id = 1, filePath = file.path, fileName = file.name,
            durationSeconds = 20, fileSizeBytes = file.length(), startedAtTimestamp = 10_000,
            driveFileId = "private_backup_1")
        fake.clipList = listOf(clip)
        fake.eventList = listOf(fake.eventList.single().copy(timestamp = 11_000))
        val shared = pair(guest.token)
        val original = pair(owner)
        suspend fun event(client: CameraClient) = client.events(10_000, 30_000).single()
        val local = event(shared)
        assertEquals(ClipState.READY, local.clipState)
        assertFalse(local.clipBackedUp)
        assertNull(local.driveFileId)
        val output = java.io.ByteArrayOutputStream()
        shared.downloadClip(requireNotNull(local.clipId), output)
        assertArrayEquals(file.readBytes(), output.toByteArray())
        assertEquals(clip.driveFileId, event(original).driveFileId)

        fake.clipList = listOf(clip.copy(localAvailable = false))
        val expired = event(shared)
        assertEquals(ClipState.NONE, expired.clipState)
        assertNull(expired.clipId)
        assertNull(expired.driveFileId)
        assertFalse(expired.clipBackedUp)
        assertEquals(ClipState.DRIVE_ONLY, event(original).clipState)
        fake.clipList = listOf(clip.copy(localAvailable = false, driveFileId = null))
        assertEquals(expired, event(shared))
        assertEquals(ClipState.DELETED, event(original).clipState)
    }

    private fun startDownload(code: String) = Socket().apply {
        soTimeout = 5_000
        receiveBufferSize = 32_768
        connect(InetSocketAddress("127.0.0.1", this@FamilySharingTest.port), 3_000)
        getOutputStream().write(("GET /api/clips/1/video HTTP/1.1\r\n" +
            "Authorization: Bearer $code\r\n\r\n").toByteArray())
        // Read exactly the header. Keep the small receive window full until revocation.
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val next = getInputStream().read()
            check(next >= 0 && head.length < 8192)
            head.append(next.toChar())
        }
        assertTrue(head.startsWith("HTTP/1.1 200"))
        assertEquals(0, getInputStream().read())
    }

    private fun Socket.received(): Long {
        var count = 1L
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val n = try { getInputStream().read(chunk) } catch (_: SocketException) { break }
            if (n < 0) break
            count += n
        }
        return count
    }

    @Test fun aClipLookupFinishingAfterRevocationCannotStartSending() {
        duringLookup = {
            grants = grants.filterNot { it.id == guest.id }
            server.dropViewers()
        }
        assertLookupRejected(401)
    }

    @Test fun aWorkerFromAPreviousServerCannotStartSendingAfterRestart() {
        duringLookup = {
            server.stop()
            // Simulate a database read that finished despite worker pool cancellation.
            Thread.interrupted()
            check(server.start())
        }
        assertLookupRejected(503)
    }

    private fun assertLookupRejected(status: Int) {
        val file = File.createTempFile("perch-family", ".mp4").apply {
            deleteOnExit()
            writeText("test clip data")
        }
        fake.clipList = listOf(RecordingItem(id = 1, filePath = file.path, fileName = "clip",
            durationSeconds = 1, fileSizeBytes = file.length()))
        Socket("127.0.0.1", port).use { client ->
            client.soTimeout = 5_000
            client.getOutputStream().write(("GET /api/clips/1/video HTTP/1.1\r\n" +
                "Authorization: Bearer ${guest.token}\r\n\r\n").toByteArray())
            val reply = client.getInputStream().bufferedReader().readText()
            assertTrue(reply.startsWith("HTTP/1.1 $status"))
            assertFalse(reply.contains("test clip data"))
        }
    }

    @Test fun revocationInterruptsJustTheRemovedViewersActiveDownload() = runBlocking {
        val size = 16L * 1024 * 1024
        val file = File.createTempFile("perch-family", ".mp4").apply { deleteOnExit() }
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        fake.clipList = listOf(RecordingItem(id = 1, filePath = file.path, fileName = "clip",
            durationSeconds = 60, fileSizeBytes = size))
        startDownload(guest.token).use { removed ->
            startDownload(other.token).use { retained ->
                startDownload(owner).use { original ->
                    pair(owner).revoke(guest.id)
                    assertTrue("Revoked transfer sent the full clip", removed.received() < size)
                    assertEquals(size, retained.received())
                    assertEquals(size, original.received())
                }
            }
        }
    }
}

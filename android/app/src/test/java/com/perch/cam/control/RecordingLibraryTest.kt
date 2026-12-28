package com.perch.cam.control

import com.perch.cam.data.RecordingItem
import com.perch.cam.viewer.CameraClient
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.ClipState
import com.perch.cam.viewer.PairedCamera
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingLibraryTest {
    @get:Rule val files = TemporaryFolder()
    private val fake = FakeBackend().apply { eventList = emptyList() }
    private val owner = "test-owner"
    private val family = listOf(FamilyCode.create("Live", false), FamilyCode.create("Clips", true))
    private val backend = object : ControlBackend by fake {
        override suspend fun recordings(before: Long?, limit: Int) =
            fake.clipList.filter { before == null || it.id < before }.sortedByDescending { it.id }.take(limit)
    }
    private val api = ControlApi(backend, guests = { family }) { owner }
    private suspend fun list(query: Map<String, String> = emptyMap(), token: String? = owner, method: String = "GET") =
        api.handle(ControlApi.Request(method, "/api/recordings", query,
            token?.let { mapOf("authorization" to "Bearer $it") }.orEmpty()))

    @Test fun onlyTheOwnerCanListRecordingsAndPagingIsBounded() = runBlocking {
        assertEquals(401, list(token = null).status)
        for (guest in family) assertEquals(403, list(token = guest.token).status)
        assertEquals(405, list(method = "POST").status)
        for (key in listOf("limit", "before")) {
            for (bad in listOf("0", "-1", "abc", "99999999999999999999999")) {
                assertEquals(400, list(mapOf(key to bad)).status)
            }
        }
        assertEquals(400, list(mapOf("limit" to "101")).status)
        assertEquals(200, list(mapOf("limit" to "100")).status)
    }

    @Test fun browseWithoutAlertsAndRetrieveAnExactFileAcrossPageChanges() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val server = ControlServer(api, port)
        val data = ByteArray(32001) { (it % 127).toByte() }
        val file = files.newFile("private-name.mp4").apply { writeBytes(data) }
        fun row(id: Long) = RecordingItem(id, file.path, file.name, 20, file.length(),
            startedAtTimestamp = 1_700_000_000_000L, recovered = id == 52L)
        fake.clipList = (1L..52L).map { row(it) }
        val body = list().body
        assertFalse(body.contains(file.name))
        assertFalse(body.contains("filePath"))
        assertFalse(body.contains("fileName"))
        assertTrue(server.start())
        fun client(code: String) = CameraClient { PairedCamera("cam-1", "Porch", port, code, listOf("127.0.0.1")) }
        try {
            val viewer = client(owner)
            val page = viewer.recordings()
            assertEquals((52L downTo 3L).toList(), page.items.map { it.event.clipId })
            assertEquals(3L, page.nextBefore)
            assertTrue(page.items.first().recovered)
            assertEquals(ClipState.READY, page.items.first().event.clipState)
            val out = ByteArrayOutputStream()
            viewer.downloadClip(requireNotNull(page.items.first().event.clipId), out)
            assertArrayEquals(data, out.toByteArray())

            // A newer file appears and the previous cursor row expires.
            fake.clipList = listOf(row(53), row(2), row(1).copy(localAvailable = false, driveFileId = "drive_1"))
            val next = viewer.recordings(page.nextBefore)
            assertEquals(listOf(2L, 1L), next.items.map { it.event.clipId })
            assertEquals(ClipState.DRIVE_ONLY, next.items.last().event.clipState)
            assertEquals("drive_1", next.items.last().event.driveFileId)
            assertNull(next.nextBefore)
            for (guest in family) {
                val error = runCatching { client(guest.token).recordings() }.exceptionOrNull()
                assertEquals(403, (error as CameraHttpException).status)
            }
        } finally {
            server.stop()
        }
    }
}

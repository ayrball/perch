package com.perch.cam.control

import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import com.perch.cam.util.MiniJson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FamilyEventPrivacyTest {
    @get:Rule val files = TemporaryFolder()
    private val family = FamilyCode.create("Pat", true)
    private val events = (1L..5L).map { id ->
        AlertEvent(id = id, type = AlertType.MOTION, title = "Motion", description = "", timestamp = id * 100_000)
    }

    private fun clip(id: Long, local: Boolean, drive: String?) = RecordingItem(
        id = id, filePath = "", fileName = "", durationSeconds = 30, fileSizeBytes = 4096,
        startedAtTimestamp = id * 100_000, localAvailable = local, driveFileId = drive
    )

    private val privateClip by lazy {
        clip(4, true, null).copy(
            filePath = files.newFile("private.mp4").path,
            recovered = true,
            uploadStatus = UploadStatus.PRIVATE_LOCAL
        )
    }
    private val sharedClip by lazy { clip(1, true, "local-backup").copy(filePath = files.newFile("shared.mp4").path) }

    private val backend = object : ControlBackend by FakeBackend() {
        override suspend fun events(limit: Int, from: Long, to: Long) = this@FamilyEventPrivacyTest.events
        override suspend fun clips(from: Long, to: Long) = listOf(
            sharedClip,
            clip(2, false, "remote-backup"),
            clip(3, false, null),
            privateClip
        )
        override suspend fun clip(id: Long) = listOf(privateClip, sharedClip).find { it.id == id }
        override suspend fun recordings(before: Long?, limit: Int) = listOf(
            privateClip.copy(id = 7, recovered = false),
            privateClip.copy(id = 6, driveFileId = "backup"),
            privateClip.copy(id = 5, localAvailable = false, driveFileId = "remote"),
            privateClip,
            clip(2, true, null).copy(recovered = true),
            sharedClip
        )
        override fun currentClipStart() = 490_000L
    }
    private val api = ControlApi(backend, clock = { 510_000L }, guests = { listOf(family) }) { "owner" }

    private suspend fun get(token: String, path: String, camera: ControlApi = api) = camera.handle(ControlApi.Request(
        "GET", path, headers = mapOf("authorization" to "Bearer $token")
    ))

    private suspend fun body(token: String, camera: ControlApi = api): String {
        val response = get(token, "/api/events", camera)
        assertEquals(200, response.status)
        return response.body
    }

    private fun row(index: Int, state: String, id: Long? = null, drive: String? = null) =
        events[index].toJsonMap() + mapOf(
            "clipState" to state,
            "clipId" to id,
            "clipStart" to id?.times(100_000L),
            "clipSeconds" to id?.let { 30L },
            "clipBytes" to id?.let { 4096L },
            "clipBackedUp" to (drive != null),
            "driveFileId" to drive
        )

    @Test fun familySeesOnlyLocalClipDetailsAndNoBackupInformation() = runBlocking {
        val expected = listOf(
            row(0, "ready", 1),
            row(1, "none"),
            row(2, "none"),
            row(3, "none"),
            row(4, "recording")
        )
        assertEquals(MiniJson.stringify(expected), body(family.token))
    }

    private suspend fun assertEventMatch(
        at: Long,
        clips: List<RecordingItem>,
        ownerClip: RecordingItem,
        familyClip: RecordingItem?
    ) {
        val event = events.first().copy(timestamp = at)
        val source = FakeBackend().apply {
            eventList = listOf(event)
            clipList = clips
        }
        val camera = ControlApi(source, clock = { 440_000L }, guests = { listOf(family) }) { "owner" }
        fun expected(clip: RecordingItem?): String {
            val match = if (clip == null) ClipMatcher.Match("none") else ClipMatcher.Match("ready", clip)
            return MiniJson.stringify(listOf(event.toJsonMap() + match.toJsonMap()))
        }
        assertEquals(expected(ownerClip), body("owner", camera))
        assertEquals(expected(familyClip), body(family.token, camera))
    }

    @Test fun privateOverlapDoesNotExposeAnOlderSharedClip() = runBlocking {
        val older = sharedClip.copy(startedAtTimestamp = 390_000)
        assertEventMatch(405_000, listOf(older, privateClip), privateClip, null)
    }

    @Test fun privateMatchDoesNotFallBackToTheLastSecondOfASharedClip() = runBlocking {
        val previous = sharedClip.copy(startedAtTimestamp = 370_000)
        assertEventMatch(401_000, listOf(privateClip, previous), privateClip, null)
    }

    @Test fun privateTailWinsOverAnOlderTailButNotExactSharedCoverage() = runBlocking {
        val older = sharedClip.copy(startedAtTimestamp = 399_500)
        assertEventMatch(430_500, listOf(older, privateClip), privateClip, null)
        val exact = older.copy(durationSeconds = 32)
        assertEventMatch(430_500, listOf(privateClip, exact), exact, exact.copy(driveFileId = null))
    }

    @Test fun highestIdWinsEqualStartsBeforeFamilyRedaction() = runBlocking {
        val lower = sharedClip.copy(startedAtTimestamp = privateClip.startedAt)
        assertEventMatch(400_000, listOf(lower, privateClip), privateClip, null)
        val higher = lower.copy(id = 5)
        assertEventMatch(400_000, listOf(privateClip, higher), higher, higher.copy(driveFileId = null))
    }

    @Test fun recentPrivateClipDoesNotAppearAsRecording() = runBlocking {
        // The event is still inside the 20-second indexing window.
        assertEventMatch(429_000, listOf(privateClip), privateClip, null)
    }

    @Test fun onlyOwnerCanDownloadPrivateClipById() = runBlocking {
        val path = "/api/clips/4/video"
        val denied = get(family.token, path)
        assertEquals(404, denied.status)
        assertNull(denied.file)
        val owner = get("owner", path)
        assertEquals(200, owner.status)
        assertEquals(privateClip.filePath, owner.file?.path)
        assertEquals(sharedClip.filePath, get(family.token, "/api/clips/1/video").file?.path)
    }

    @Test fun onlyOwnerCanListPrivateRecording() = runBlocking {
        val denied = get(family.token, "/api/recordings")
        assertEquals(403, denied.status)
        assertFalse(denied.body.contains("privateLocal"))
        val owner = get("owner", "/api/recordings")
        assertEquals(200, owner.status)
        val items = listOf(
            ClipMatcher.Match("ready", privateClip).toJsonMap() + mapOf("recovered" to true, "privateLocal" to true),
            ClipMatcher.Match("ready", clip(2, true, null)).toJsonMap() + ("recovered" to true),
            ClipMatcher.Match("ready", sharedClip).toJsonMap() + ("recovered" to false)
        )
        assertEquals(MiniJson.stringify(mapOf("items" to items, "nextBefore" to null)), owner.body)
    }

    @Test fun ownerKeepsBackupAndDeletedClipDetails() = runBlocking {
        val expected = listOf(
            row(0, "ready", 1, "local-backup"),
            row(1, "drive_only", 2, "remote-backup"),
            row(2, "deleted", 3),
            row(3, "ready", 4),
            row(4, "recording")
        )
        assertEquals(MiniJson.stringify(expected), body("owner"))
    }
}

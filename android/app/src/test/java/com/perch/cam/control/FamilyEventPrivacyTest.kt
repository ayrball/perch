package com.perch.cam.control

import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.RecordingItem
import com.perch.cam.util.MiniJson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class FamilyEventPrivacyTest {
    private val family = FamilyCode.create("Pat", true)
    private val events = (1L..5L).map { id ->
        AlertEvent(id = id, type = AlertType.MOTION, title = "Motion", description = "", timestamp = id * 100_000)
    }

    private fun clip(id: Long, local: Boolean, drive: String?) = RecordingItem(
        id = id, filePath = "", fileName = "", durationSeconds = 30, fileSizeBytes = 4096,
        startedAtTimestamp = id * 100_000, localAvailable = local, driveFileId = drive
    )

    private val backend = object : ControlBackend by FakeBackend() {
        override suspend fun events(limit: Int, from: Long, to: Long) = this@FamilyEventPrivacyTest.events
        override suspend fun clips(from: Long, to: Long) = listOf(
            clip(1, true, "local-backup"),
            clip(2, false, "remote-backup"),
            clip(3, false, null)
        )
        override fun currentClipStart() = 490_000L
    }
    private val api = ControlApi(backend, clock = { 510_000L }, guests = { listOf(family) }) { "owner" }

    private suspend fun body(token: String): String {
        val response = api.handle(ControlApi.Request(
            "GET", "/api/events", headers = mapOf("authorization" to "Bearer $token")
        ))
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

    @Test fun ownerKeepsBackupAndDeletedClipDetails() = runBlocking {
        val expected = listOf(
            row(0, "ready", 1, "local-backup"),
            row(1, "drive_only", 2, "remote-backup"),
            row(2, "deleted", 3),
            row(3, "none"),
            row(4, "recording")
        )
        assertEquals(MiniJson.stringify(expected), body("owner"))
    }
}

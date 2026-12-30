package com.perch.cam.viewer

import com.perch.cam.ui.locationLabel
import com.perch.cam.ui.playbackWarning
import com.perch.cam.util.MiniJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class RecordingPageTest {
    private val ready = mapOf<String, Any?>(
        "clipId" to 9L, "clipStart" to 1_700_000_000_000L, "clipSeconds" to 12L,
        "clipBytes" to 4_500_000_000L, "clipState" to "ready", "clipBackedUp" to false,
        "driveFileId" to null, "recovered" to false
    )
    private val drive = ready + mapOf(
        "clipId" to 7L, "clipState" to "drive_only", "clipBackedUp" to true,
        "driveFileId" to "aZ_0-1", "recovered" to true
    )

    private fun page(vararg items: Any?, next: Any? = null) =
        MiniJson.stringify(mapOf("items" to items.toList(), "nextBefore" to next))

    private fun rejects(body: String, before: Long? = null) {
        assertThrows(IOException::class.java) { RecordingPage.parse("cam", body, before) }
    }

    @Test
    fun mapsClipsToPlaybackEventsAndPreservesLongValues() {
        val result = RecordingPage.parse("cam", page(ready, drive, next = 7L), 10L)
        assertEquals(7L, result.nextBefore)
        assertEquals(listOf(9L, 7L), result.items.map { it.event.id })
        val (local, remote) = result.items
        assertEquals("cam", local.event.cameraId)
        assertEquals(EventKind.SYSTEM, local.event.kind)
        assertEquals(9L, local.event.clipId)
        assertEquals(1_700_000_000_000L, local.event.timestamp)
        assertEquals(local.event.timestamp, local.event.clipStart)
        assertEquals(ClipState.READY, local.event.clipState)
        assertNull(local.event.driveFileId)
        assertEquals(12L, local.seconds)
        assertEquals(4_500_000_000L, local.bytes)
        assertEquals(ClipState.DRIVE_ONLY, remote.event.clipState)
        assertEquals(true, remote.event.clipBackedUp)
        assertEquals("aZ_0-1", remote.event.driveFileId)
        assertEquals(true, remote.recovered)
    }

    @Test
    fun privateLocalRequiresABooleanAndARecoveredLocalClipWithoutBackup() {
        val recovered = ready + ("recovered" to true)
        val flag = "privateLocal" to true
        val item = RecordingPage.parse("cam", page(recovered + flag)).items.single()
        assertEquals(true, item.privateLocal)
        assertEquals("Owner only · No automatic Drive backup", item.locationLabel())
        assertEquals("Perch could not confirm why this clip was saved. Playback may be incomplete.", item.playbackWarning())

        for (value in listOf(null, "true", "false", 1L, emptyList<Any>(), emptyMap<String, Any>())) {
            rejects(page(recovered + ("privateLocal" to value)))
        }
        rejects(page(ready + flag))
        rejects(page(drive + flag))
        rejects(page(drive + ("clipState" to "ready") + flag))
    }

    @Test
    fun absentAndFalseFlagsKeepExistingLabels() {
        val (local, remote) = RecordingPage.parse("cam", page(ready, drive)).items
        assertEquals(false, local.privateLocal)
        assertEquals(false, remote.privateLocal)
        assertEquals("Camera phone", local.locationLabel())
        assertNull(local.playbackWarning())
        assertEquals("Drive only", remote.locationLabel())
        assertEquals("Recovered recording. Playback may be incomplete.", remote.playbackWarning())

        val backedUp = drive + mapOf("clipState" to "ready", "privateLocal" to false)
        val item = RecordingPage.parse("cam", page(backedUp)).items.single()
        assertEquals(false, item.privateLocal)
        assertEquals("Phone and Drive", item.locationLabel())
        assertEquals(remote.playbackWarning(), item.playbackWarning())
    }

    @Test
    fun acceptsEmptyLastPageAndLocalBackup() {
        assertEquals(RecordingPage(emptyList(), null), RecordingPage.parse("cam", page(), 7L))
        val backedUp = drive + ("clipState" to "ready")
        val event = RecordingPage.parse("cam", page(backedUp)).items.single().event
        assertEquals(ClipState.READY, event.clipState)
        assertEquals("aZ_0-1", event.driveFileId)
    }

    @Test
    fun rejectsOverlappingIdsAndInvalidCursors() {
        rejects(page(ready), 9L)
        rejects(page(ready), 8L)
        rejects(page(ready, ready))
        rejects(page(drive, ready))
        rejects(page(ready, drive, next = 8L), 10L)
        rejects(page(ready, drive, next = 6L), 10L)
        rejects(page(next = 7L), 10L)
        rejects(page(next = 7L))
        rejects(page(next = 10L), 10L)
        rejects(page(next = 11L), 10L)
        rejects(page(next = 0L))
        rejects(page(next = "7"))
    }

    @Test
    fun rejectsMalformedPagesAndRowsWithoutReturningPartialResults() {
        rejects("{")
        rejects("""{"items":[]}""")
        rejects("""{"items":{},"nextBefore":null}""")
        rejects(page(ready, null))
        rejects(page(*(51 downTo 1).map { ready + ("clipId" to it) }.toTypedArray()))
        for (key in ready.keys) rejects(page(ready - key))
        for ((key, value) in mapOf(
            "clipId" to 0L, "clipStart" to -1L, "clipSeconds" to 0.5,
            "clipBytes" to -1L, "clipState" to "deleted", "recovered" to "false",
            "clipBackedUp" to 1L, "driveFileId" to 42L
        )) rejects(page(ready, drive + (key to value)))
    }

    @Test
    fun rejectsUnsafeOrInconsistentDriveMetadata() {
        for (id in listOf("", "../file", "id?x", "a".repeat(201), null)) {
            rejects(page(drive + ("driveFileId" to id)))
        }
        rejects(page(ready + ("clipState" to "drive_only")))
        rejects(page(ready + ("clipBackedUp" to true)))
        rejects(page(ready + ("driveFileId" to "id")))
    }
}

package com.perch.cam.control

import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.RecordingItem
import com.perch.cam.util.LocalNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ByteRangeTest {
    private fun part(first: Long, last: Long) = ByteRange.Parsed.Part(ByteRange(first, last))

    @Test
    fun understandsTheFormsPlayersUse() {
        assertEquals(part(0, 99), ByteRange.parse("bytes=0-", 100))
        assertEquals(part(10, 19), ByteRange.parse("bytes=10-19", 100))
        assertEquals(part(90, 99), ByteRange.parse("bytes=-10", 100))
        assertEquals(part(50, 99), ByteRange.parse("bytes=50-500", 100))
        assertEquals(part(0, 99), ByteRange.parse("bytes=-500", 100))
    }

    @Test
    fun ignoresWhatItDoesNotUnderstand() {
        for (h in listOf(null, "", "bytes=-", "bytes=5-2", "bytes=0-1,5-6", "items=0-1", "bytes=99999999999999999999-"))
            assertEquals(h, ByteRange.Parsed.Whole, ByteRange.parse(h, 100))
    }

    @Test
    fun refusesRangesPastTheEnd() {
        assertEquals(ByteRange.Parsed.Unsatisfiable, ByteRange.parse("bytes=100-", 100))
        assertEquals(ByteRange.Parsed.Unsatisfiable, ByteRange.parse("bytes=-0", 100))
    }
}

class ClipMatcherTest {
    private fun event(at: Long, type: AlertType = AlertType.MOTION) = AlertEvent(id = 1, type = type, title = "", description = "", timestamp = at)
    private fun clip(start: Long, seconds: Long, local: Boolean = true, drive: String? = null) = RecordingItem(
        id = start, filePath = "", fileName = "", durationSeconds = seconds, fileSizeBytes = 1,
        startedAtTimestamp = start, localAvailable = local, driveFileId = drive
    )
    private val now = 10_000_000L

    @Test
    fun findsTheClipThatCoversTheEvent() {
        val m = ClipMatcher(listOf(clip(200_000, 60), clip(100_000, 60)), null, now)
        assertEquals(100_000L, m.match(event(130_000)).clip?.id)
        assertEquals("ready", m.match(event(130_000)).state)
        assertEquals("none", m.match(event(180_000)).state)
    }

    @Test
    fun saysWhereAClipIsWhenThePhoneNoLongerHasIt() {
        assertEquals("drive_only", ClipMatcher(listOf(clip(1_000, 60, local = false, drive = "d")), null, now).match(event(5_000)).state)
        assertEquals("deleted", ClipMatcher(listOf(clip(1_000, 60, local = false)), null, now).match(event(5_000)).state)
    }

    @Test
    fun anEventInTheUnfinishedClipIsStillRecording() {
        assertEquals("recording", ClipMatcher(emptyList(), now - 120_000, now).match(event(now - 60_000)).state)
        assertEquals("recording", ClipMatcher(emptyList(), null, now).match(event(now - 5_000)).state)
        assertEquals("none", ClipMatcher(emptyList(), null, now).match(event(now, AlertType.SYSTEM)).state)
    }

    @Test
    fun rowsFromOlderBuildsGetAStartTime() {
        val old = RecordingItem(filePath = "", fileName = "", durationSeconds = 60, fileSizeBytes = 1, createdAtTimestamp = 100_000)
        assertEquals(40_000L, old.startedAt)
        assertEquals(100_000L, old.endedAt)
    }
}

class StaticPagesTest {
    @Test
    fun onlyPlainPathsInsideThePageFolderAreServed() {
        assertEquals("index.html", AssetPages.normalize("/"))
        assertEquals("assets/index-Ab_1.js", AssetPages.normalize("/assets/index-Ab_1.js"))
        for (bad in listOf("/../x.html", "/a/../../x.js", "/a//b.js", "/.env", "/a\\b.js", "/%2e%2e/x.js")) assertNull(bad, AssetPages.normalize(bad))
    }
}

class LocalNetworkTest {
    private fun ip(s: String) = s.split('.').map { it.toInt().toByte() }.toByteArray()

    @Test
    fun recognisesTailscaleAddresses() {
        for (a in listOf("100.64.0.1", "100.101.102.103", "100.127.255.254")) assertTrue(a, LocalNetwork.isSharedRange(ip(a)))
        for (a in listOf("100.63.0.1", "100.128.0.1", "192.168.1.1", "8.8.8.8")) assertFalse(a, LocalNetwork.isSharedRange(ip(a)))
    }
}

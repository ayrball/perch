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
    fun aLaterClipCannotStealAnEventJustBeforeRollover() {
        val first = clip(10_000, 30)
        val next = clip(40_000, 30)
        for (rows in listOf(listOf(first, next), listOf(next, first))) {
            val matcher = ClipMatcher(rows, null, now)
            assertEquals(first, matcher.match(event(39_999)).clip)
            assertEquals(next, matcher.match(event(40_000)).clip)
            assertEquals(next, matcher.match(event(40_001)).clip)
        }
    }

    @Test
    fun aFutureFileIsNotEvidenceForAnEarlierEvent() {
        val next = clip(40_000, 30)
        assertEquals("none", ClipMatcher(listOf(next), null, now).match(event(39_999)).state)
        assertEquals("none", ClipMatcher(emptyList(), 40_000, now).match(event(39_999)).state)
    }

    @Test
    fun aLiveFileWinsOverTheRoundedEndOfThePreviousFile() {
        val old = clip(10_000, 30)
        val matcher = ClipMatcher(listOf(old), 40_300, now)
        assertEquals(old, matcher.match(event(40_299)).clip)
        val current = matcher.match(event(40_300))
        assertEquals("recording", current.state)
        assertNull(current.clip)
    }

    @Test
    fun exactCoverageWinsOverAnEstimatedTail() {
        val exact = clip(10_000, 40, local = false, drive = "cloud")
        val tail = clip(20_000, 20)
        val match = ClipMatcher(listOf(tail, exact), null, now).match(event(40_300))
        assertEquals(exact, match.clip)
        assertEquals("drive_only", match.state)
    }

    @Test
    fun overlappingRowsPreferLatestStartThenLatestId() {
        val first = clip(10_000, 60)
        val second = clip(20_000, 60)
        val third = second.copy(id = 30_000)
        for (rows in listOf(listOf(first, second, third), listOf(third, first, second))) {
            assertEquals(third, ClipMatcher(rows, null, now).match(event(25_000)).clip)
        }
    }

    @Test
    fun subsecondClipsRetainOnlyTheirOwnTrailingTolerance() {
        val short = clip(10_000, 0)
        val matcher = ClipMatcher(listOf(short), null, now)
        assertNull(matcher.match(event(9_999)).clip)
        assertEquals(short, matcher.match(event(10_000)).clip)
        assertEquals(short, matcher.match(event(10_999)).clip)
        assertNull(matcher.match(event(11_001)).clip)
    }

    @Test
    fun aClockRollbackDoesNotLeaveUnmatchedEventsRecordingForever() {
        for (start in listOf(null, now - 30_000L)) {
            assertEquals("none", ClipMatcher(emptyList(), start, now).match(event(now + 60_000)).state)
        }
        val matcher = ClipMatcher(emptyList(), null, now)
        assertEquals("recording", matcher.match(event(now)).state)
        assertEquals("recording", matcher.match(event(now - 19_999)).state)
        assertEquals("none", matcher.match(event(now - 20_000)).state)
    }

    @Test
    fun aFullDayPageAgreesWithAReferenceScanAcrossTheMaximumClipWindow() {
        val rows = (1L..20_000L).map { index ->
            clip(index * 30_000L, if (index % 47L == 0L) 90 else 29)
        }
        val matcher = ClipMatcher(rows.asReversed(), null, 700_000_000)
        repeat(500) { i ->
            val at = (1 + (i * 107) % 20_000) * 30_000L + listOf(0L, 29_999L, -1L, 15_000L)[i % 4]
            val expected = rows.lastOrNull { at >= it.startedAt && at < it.endedAt }
                ?: rows.lastOrNull { at >= it.startedAt && at <= it.endedAt + 1_000 }
            assertEquals("event at $at", expected, matcher.match(event(at)).clip)
        }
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

package com.perch.cam.camera

import com.perch.cam.backup.DriveClip
import com.perch.cam.backup.DriveJanitor
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipPolicyTest {
    private fun roll(s: Segment<String>, seconds: Long, now: Long, mode: RecordMode = RecordMode.MOTION) =
        ClipPolicy.shouldRollOver(mode, s, seconds, maxSeconds = 300, nowMs = now)

    @Test
    fun aQuietFileEndsAfterHalfAMinute() {
        val s = Segment("a", 0)
        assertFalse(roll(s, 29, 29_000))
        assertTrue(roll(s, 30, 30_000))
        assertFalse(roll(s, 30, 30_000, RecordMode.CONTINUOUS))
    }

    @Test
    fun aClipGoesOnUntilItIsQuiet() {
        val s = Segment("a", 0).apply { onMotion(28_000); onPerson(60_000) }
        assertFalse(roll(s, 69, 69_000))
        assertTrue(roll(s, 70, 70_000))
        assertTrue("the longest clip still ends", roll(s.apply { onMotion(300_000) }, 300, 300_000))
    }

    @Test
    fun withoutDetectorsEverythingIsKept() {
        val s = PerchSettings(motionDetectionEnabled = false, objectDetectionEnabled = false)
        assertEquals(RecordMode.CONTINUOUS, ClipPolicy.effectiveMode(s))
        assertEquals(RecordMode.MOTION, ClipPolicy.effectiveMode(s.copy(objectDetectionEnabled = true)))
    }
}

class IdleHoldTest {
    private val hold = IdleHold<String>()
    private fun finish(name: String, start: Long, motionAt: Long? = null, mode: RecordMode = RecordMode.MOTION) =
        hold.onFinished(Segment(name, start).apply { durationSeconds = 30; motionAt?.let(::onMotion) }, mode)
            .let { d -> d.save.map { it.file } to d.discard.map { it.file } }

    @Test
    fun quietFilesAreDiscardedOneFileLater() {
        assertEquals(emptyList<String>() to emptyList<String>(), finish("a", 0))
        assertEquals(emptyList<String>() to listOf("a"), finish("b", 30_000))
    }

    @Test
    fun theQuietFileBeforeAnEarlyMotionIsKept() {
        finish("a", 0)
        assertEquals(listOf("a", "b") to emptyList<String>(), finish("b", 30_000, motionAt = 33_000))
        assertNull(hold.flush())
    }

    @Test
    fun motionLaterInAFileDoesNotNeedTheOneBefore() {
        finish("a", 0)
        assertEquals(listOf("b") to listOf("a"), finish("b", 30_000, motionAt = 50_000))
    }

    @Test
    fun aQuietFileFromLongAgoIsNotTheStartOfTheNextClip() {
        finish("a", 0)
        assertEquals(listOf("b") to listOf("a"), finish("b", 7_200_000, motionAt = 7_201_000))
    }

    @Test
    fun switchingToContinuousKeepsTheHeldFile() {
        finish("a", 0)
        assertEquals(listOf("a", "b") to emptyList<String>(), finish("b", 30_000, mode = RecordMode.CONTINUOUS))
    }

    @Test
    fun lateMotionInAnOldFileStaysWithThatFile() {
        val old = Segment("old", 0)
        val new = Segment("new", 30_000)
        old.onMotion(31_000)
        assertTrue(old.hadActivity)
        assertFalse(new.hadActivity)
    }
}

class DriveJanitorTest {
    private val day = 24L * 60 * 60 * 1000
    private val gb = 1024L * 1024L * 1024L
    private val now = 100 * day
    private fun clip(id: String, ageDays: Long, size: Long = gb) = DriveClip(id, size, now - ageDays * day)
    private fun ids(c: List<DriveClip>) = c.map { it.id }

    @Test
    fun neverTouchesClipsFromBeforeCleanUpExisted() {
        val before = clip("before", 90).copy(mayDelete = false)
        assertEquals(listOf("old"), ids(DriveJanitor.plan(listOf(before, clip("old", 15)), now, 14, 1)))
        assertEquals(emptyList<String>(), ids(DriveJanitor.planForFullDrive(listOf(before), gb)))
    }

    @Test
    fun deletesByAge() {
        assertEquals(listOf("old"), ids(DriveJanitor.plan(listOf(clip("new", 1), clip("old", 15)), now, 14, 0)))
    }

    @Test
    fun deletesTheOldestOverTheSizeLimit() {
        val clips = listOf(clip("c", 1), clip("a", 3), clip("b", 2))
        assertEquals(listOf("a"), ids(DriveJanitor.plan(clips, now, 14, 2)))
        assertEquals(listOf("a", "b"), ids(DriveJanitor.plan(clips, now, 14, 2, needBytes = gb)))
    }

    @Test
    fun zeroMeansNoLimit() {
        assertTrue(DriveJanitor.plan(listOf(clip("a", 5000)), now, 0, 0).isEmpty())
    }

    @Test
    fun aFullDriveOnlyLosesClipsWhenThatHelps() {
        val clips = listOf(clip("b", 1), clip("a", 2))
        assertEquals(listOf("a"), ids(DriveJanitor.planForFullDrive(clips, 10)))
        assertTrue(DriveJanitor.planForFullDrive(clips, 3 * gb).isEmpty())
    }
}

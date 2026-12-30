package com.perch.cam.camera

import com.perch.cam.backup.DriveClip
import com.perch.cam.backup.DriveJanitor
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.UploadStatus
import com.perch.cam.storage.orphanUploadStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipPolicyTest {
    private fun roll(s: Segment<String>, seconds: Long, now: Long, mode: RecordMode = RecordMode.MOTION) =
        ClipPolicy.shouldRollOver(mode, mode, s, seconds, maxSeconds = 300, nowMs = now)

    @Test
    fun aQuietFileEndsAfterHalfAMinute() {
        val s = Segment("a", 0, 0)
        assertFalse(roll(s, 29, 29_000))
        assertTrue(roll(s, 30, 30_000))
        assertFalse(roll(s, 30, 30_000, RecordMode.CONTINUOUS))
    }

    @Test
    fun aClipGoesOnUntilItIsQuiet() {
        val s = Segment("a", 0, 0).apply { onMotion(28_000); onPerson(60_000) }
        assertFalse(roll(s, 69, 69_000))
        assertTrue(roll(s, 70, 70_000))
        assertTrue("the longest clip still ends", roll(s.apply { onMotion(300_000) }, 300, 300_000))
    }

    @Test
    fun recordedTimeDoesNotGoBackwardsOnLateOrEmptyCameraStats() {
        val segment = Segment("clip", 1_700_000_000_000L, 20_000L)
        assertEquals(0L, segment.noteDuration(-1L))
        assertEquals(13L, segment.noteDuration(13_999_999_999L))
        assertEquals(13L, segment.noteDuration(7_000_000_000L))
        assertEquals(13L, segment.noteDuration(0L))
        assertEquals(14L, segment.noteDuration(14_000_000_000L))
        assertEquals(14L, segment.durationSeconds)
        assertEquals(1_700_000_000_000L, segment.startedAtMs)
    }

    @Test
    fun finalStatsWorkWithoutAnyProgressEvents() {
        val segment = Segment("clip", 10_000L, 40_000L)
        assertEquals(61L, segment.noteDuration(61_234_000_000L))
        assertEquals(61L, segment.durationSeconds)
    }

    @Test
    fun aRepeatedClockReadingCannotReuseTheRecordingPath() {
        for (mode in RecordMode.entries) {
            val names = List(100) { recordingFileName(1_700_000_000_000L, mode) }
            assertEquals(100, names.toSet().size)
            val prefix = if (mode == RecordMode.MOTION) "PERCH_MOTION_" else "PERCH_"
            assertTrue(names.all { it.startsWith(prefix) && it[prefix.length].isDigit() && it.endsWith(".mp4") })
            assertEquals(1, names.map { it.substringBeforeLast('_') }.toSet().size)
        }
    }

    @Test
    fun onlyNewMotionOrphansStayLocalWithoutADiscardDecision() {
        val motion = recordingFileName(0L, RecordMode.MOTION)
        val continuous = recordingFileName(0L, RecordMode.CONTINUOUS)
        assertEquals(UploadStatus.PRIVATE_LOCAL, orphanUploadStatus(motion))
        for (name in listOf(continuous, "PERCH_20260101_000000.mp4", "old_$motion", "PERCH_MOTION.mp4")) {
            assertEquals(UploadStatus.PENDING, orphanUploadStatus(name))
        }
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
        hold.onFinished(Segment(name, start, start).apply { noteDuration(30_000_000_000L); motionAt?.let(::onMotion) }, mode)
            .let { d -> d.save.map { it.file } to d.discard.map { it.file } }

    @Test fun onlyForcedDiscardStaysPrivateAndSkipsImmediateBackup() {
        val session = IdleHold<File>()
        val previous = Segment(File("previous.mp4"), 0, 0)
        session.onFinished(previous, RecordMode.MOTION)
        session.stop(awaitingFinalFile = true)
        val last = Segment(File("last.mp4"), 30_000, 30_000)
        val saved = mutableListOf<File>()
        val discarded = mutableListOf<File>()
        session.onFinished(last, RecordMode.MOTION, forceKeep = true).applyToFiles(
            save = { clip, status ->
                val item = clip.recordingItem(status)
                assertEquals(UploadStatus.PRIVATE_LOCAL, item.uploadStatus)
                assertTrue(item.recovered)
                assertFalse(item.hasMotion || item.hasFace)
                item.uploadStatus.scheduleIfPending { error("private clip scheduled backup") }
                saved.add(clip.file)
            },
            discard = { discarded.add(it) }
        )
        assertEquals(listOf(last.file), saved)
        assertEquals(listOf(previous.file), discarded)
    }

    @Test fun failedRebindStopCannotBecomeSharedPreMotionOrBeDiscardedLater() {
        val file = CameraLifetime.FinalFile()
        assertFalse(file.tryStop { error("rebind stop failed") })
        val quiet = Segment("quiet", 0, 0).apply { noteDuration(30_000_000_000L) }
        val decision = hold.onFinished(quiet, RecordMode.MOTION, file.stopFailed)
        assertEquals(quiet, decision.privateLocal)
        assertTrue(decision.save.isEmpty() && decision.discard.isEmpty())
        assertEquals(listOf("motion") to emptyList<String>(), finish("motion", 30_000, 31_000))
        assertNull(hold.flush())
    }

    @Test fun lateFailedStopKeepsOnlyItsOwnFilePrivateAndPreservesNewerPreMotion() {
        val oldFile = CameraLifetime.FinalFile()
        assertFalse(oldFile.tryStop { error("stalled recording") })
        finish("new", 60_000)
        val late = Segment("late", 0, 0)
        val decision = hold.onFinished(late, RecordMode.MOTION, oldFile.stopFailed)
        assertEquals(late, decision.privateLocal)
        assertTrue(decision.save.isEmpty() && decision.discard.isEmpty())
        assertEquals(listOf("new", "motion") to emptyList<String>(), finish("motion", 90_000, 91_000))
    }

    @Test fun forcedRetentionDoesNotChangeMotionOrPreMotionBackup() {
        finish("previous", 0)
        val last = Segment("last", 30_000, 30_000).apply { onMotion(33_000) }
        val backups = mutableListOf<String>()
        hold.onFinished(last, RecordMode.MOTION, forceKeep = true).applyToFiles(
            save = { clip, status -> status.scheduleIfPending { backups.add(clip.file) } },
            discard = { error("unexpected discard") }
        )
        assertEquals(listOf("previous", "last"), backups)
    }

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
    fun continuousToMotionEndsOnFirstStatusAndKeepsTheContinuousFile() {
        val segment = Segment("continuous", 0, 0)
        assertTrue(ClipPolicy.shouldRollOver(RecordMode.CONTINUOUS, RecordMode.MOTION, segment, 0, 300, 100))
        val result = hold.onFinished(segment, RecordMode.CONTINUOUS)
        assertEquals(listOf(segment), result.save)
        assertTrue(result.discard.isEmpty())
        assertEquals(emptyList<String>() to emptyList<String>(), finish("quiet", 200))
        assertEquals("quiet", hold.flush()?.file)
    }

    @Test
    fun motionToContinuousEndsOnFirstStatusWithoutSavingExtraQuietFiles() {
        finish("previous", 0)
        val quiet = Segment("quiet", 30_000, 30_000)
        assertTrue(ClipPolicy.shouldRollOver(RecordMode.MOTION, RecordMode.CONTINUOUS, quiet, 0, 300, 30_100))
        val result = hold.onFinished(quiet, RecordMode.MOTION)
        assertTrue(result.save.isEmpty())
        assertEquals(listOf("previous"), result.discard.map { it.file })
        assertEquals(
            listOf("continuous") to listOf("quiet"),
            finish("continuous", 30_200, mode = RecordMode.CONTINUOUS)
        )
        assertNull(hold.flush())
    }

    @Test
    fun switchingAfterEarlyMotionKeepsTheLeadInAndEachActiveFileOnce() {
        finish("previous", 0)
        val active = Segment("active", 30_000, 30_000).apply { onMotion(30_050) }
        assertTrue(ClipPolicy.shouldRollOver(RecordMode.MOTION, RecordMode.CONTINUOUS, active, 0, 300, 30_100))
        val result = hold.onFinished(active, RecordMode.MOTION)
        assertEquals(listOf("previous", "active"), result.save.map { it.file })
        assertTrue(result.discard.isEmpty())
        assertEquals(
            listOf("continuous") to emptyList<String>(),
            finish("continuous", 30_200, mode = RecordMode.CONTINUOUS)
        )
        assertNull(hold.flush())
    }

    @Test
    fun earlyActivityInTheFirstContinuousFileStillKeepsItsLeadIn() {
        finish("quiet", 0)
        assertEquals(
            listOf("quiet", "continuous") to emptyList<String>(),
            finish("continuous", 30_000, motionAt = 30_500, mode = RecordMode.CONTINUOUS)
        )
        assertNull(hold.flush())
    }

    @Test
    fun clockJumpForwardsDoesNotDropTheStartOfMotion() {
        finish("a", 0)
        val next = Segment("b", 3_630_000, 30_000).apply { onMotion(35_000) }
        assertEquals(listOf("a", "b"), hold.onFinished(next, RecordMode.MOTION).save.map { it.file })
    }

    @Test
    fun clockJumpBackDoesNotJoinTwoUnrelatedRecordings() {
        finish("a", 0)
        val next = Segment("b", 30_000, 3_630_000).apply { onMotion(3_632_000) }
        val result = hold.onFinished(next, RecordMode.MOTION)
        assertEquals(listOf("b"), result.save.map { it.file })
        assertEquals(listOf("a"), result.discard.map { it.file })
    }

    @Test
    fun aLateQuietFileCannotReplaceTheNextClipsPreroll() {
        finish("new", 60_000)
        assertEquals(emptyList<String>() to listOf("late"), finish("late", 0))
        assertEquals(listOf("new", "motion") to emptyList<String>(), finish("motion", 90_000, 91_000))
    }

    @Test
    fun lateActiveFootageIsSavedWithoutConsumingANewerHeldFile() {
        finish("new", 60_000)
        assertEquals(listOf("late") to emptyList<String>(), finish("late", 0, 1_000))
        assertEquals("new", hold.flush()?.file)
    }

    @Test
    fun lateContinuousFootageCannotRemoveTheNewerQuietFile() {
        finish("new", 60_000)
        assertEquals(listOf("late") to emptyList<String>(), finish("late", 0, mode = RecordMode.CONTINUOUS))
        assertEquals("new", hold.flush()?.file)
    }

    @Test
    fun aLateFileCannotBecomePrerollWhenTheNewerFileWasAlreadySaved() {
        finish("new", 60_000, 61_000)
        assertEquals(emptyList<String>() to listOf("late"), finish("late", 0))
        assertNull(hold.flush())
    }

    @Test
    fun aFractionalSecondDoesNotPushTheActualGapPastTheLimit() {
        val quiet = Segment("quiet", 0, 0).apply { noteDuration(30_900_000_000L) }
        hold.onFinished(quiet, RecordMode.MOTION)
        assertEquals(listOf("quiet", "motion") to emptyList<String>(), finish("motion", 40_400, 41_000))
    }

    @Test
    fun oneMillisecondBeyondTheGapLimitIsTooLate() {
        val quiet = Segment("quiet", 0, 0).apply { noteDuration(30_900_000_000L) }
        hold.onFinished(quiet, RecordMode.MOTION)
        assertEquals(listOf("motion") to listOf("quiet"), finish("motion", 40_901, 41_000))
    }

    @Test
    fun aLateQuietFileAfterStopCannotBecomePartOfTheRestartedSession() {
        assertNull(hold.stop(awaitingFinalFile = true))
        val restarted = IdleHold<String>()
        val live = Segment("new", 30_500, 30_500).apply { onMotion(31_000) }
        assertEquals(emptyList<String>() to listOf("old"), finish("old", 0))
        assertNull(hold.flush())
        assertEquals(listOf(live), restarted.onFinished(live, RecordMode.MOTION).save)
    }

    @Test
    fun stoppingDoesNotLoseTheLastActiveFilesLeadIn() {
        finish("quiet", 0)
        assertNull(hold.stop(awaitingFinalFile = true))
        assertEquals(listOf("quiet", "active") to emptyList<String>(), finish("active", 30_000, 31_000))
        assertNull(hold.flush())
    }

    @Test
    fun stoppingBetweenFilesReleasesTheHeldClipOnce() {
        finish("quiet", 0)
        assertEquals("quiet", hold.stop(awaitingFinalFile = false)?.file)
        assertNull(hold.stop(awaitingFinalFile = false))
    }

    @Test
    fun lateMotionInAnOldFileStaysWithThatFile() {
        val old = Segment("old", 0, 0)
        val new = Segment("new", 30_000, 30_000)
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

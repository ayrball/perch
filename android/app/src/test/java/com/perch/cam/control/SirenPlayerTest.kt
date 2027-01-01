package com.perch.cam.control

import com.perch.cam.voice.MediaVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SirenPlayerTest {
    private class Queue : SirenQueue {
        val commands = ArrayDeque<Runnable>()
        val timers = mutableMapOf<Runnable, Long>()
        var rejectCommands = false
        var rejectTimers = false

        override fun post(task: Runnable, delayMs: Long): Boolean {
            if (delayMs == 0L) {
                if (rejectCommands) return false
                commands.addLast(task)
            } else {
                if (rejectTimers) return false
                timers[task] = delayMs
            }
            return true
        }

        override fun cancel(task: Runnable) { timers.remove(task) }
        fun drain() { while (commands.isNotEmpty()) commands.removeFirst().run() }
    }

    private class Volume : MediaVolume {
        var level = 2
        var ignored = false
        var denied = false
        val writes = mutableListOf<Int>()
        var reads = 0
        var failedReads = IntRange.EMPTY
        var beforeCleanupRead = {}
        override fun current(): Int {
            reads++
            if (reads == 4) beforeCleanupRead()
            check(reads !in failedReads)
            return level
        }
        override fun maximum() = 7
        override fun set(level: Int) {
            writes.add(level)
            if (denied) {
                this.level = maximum() // User raises the volume while Android rejects our write.
                throw SecurityException()
            }
            if (!ignored) this.level = level
        }
    }

    private class Player : AlarmPlayer {
        var preparing = {}
        var failStart = false
        var failCleanup = false
        var starts = 0
        var stops = 0
        var releases = 0
        lateinit var reportError: () -> Unit

        override fun prepare(onError: () -> Unit) {
            reportError = onError
            preparing()
        }
        override fun start() { starts++; check(!failStart) }
        override fun stop() { stops++; check(!failCleanup) }
        override fun release() { releases++; check(!failCleanup) }
    }

    private val queue = Queue()
    private val volume = Volume()
    private val players = mutableListOf<Player>()
    private var next = Player()
    private val siren = SirenPlayer(queue, volume) {
        next.also { players.add(it); next = Player() }
    }

    private fun play() {
        siren.start(3)
        queue.drain()
    }

    @Test fun prepareFailureReleasesPartialPlayerAndAllowsRetry() {
        next.preparing = { error("prepare") }
        next.failCleanup = true
        play()
        assertEquals(1, players.single().releases)
        assertFalse(siren.active.value)
        assertTrue(volume.writes.isEmpty())
        play()
        assertEquals(1, players.last().starts)
    }

    @Test fun startStopAndReleaseFailuresStillRestoreMutedAlarm() {
        volume.level = 0
        next.failStart = true
        next.failCleanup = true
        play()
        assertFalse(siren.active.value)
        assertEquals(1, players.single().stops)
        assertEquals(1, players.single().releases)
        assertEquals(listOf(7, 0), volume.writes)
        assertTrue(queue.timers.isEmpty())
    }

    @Test fun errorCleansUpOnceAndCannotStopNewPlayer() {
        play()
        val old = players.single()
        old.reportError()
        assertFalse(siren.active.value)
        assertTrue(queue.timers.isEmpty())
        assertEquals(2, volume.level)
        play()
        old.reportError()
        assertEquals(1, old.releases)
        assertEquals(0, players.last().releases)
        assertTrue(siren.active.value)
    }

    @Test fun manualChangeSurvivesStop() {
        play()
        volume.level = 4
        siren.stop()
        queue.drain()
        assertEquals(4, volume.level)
        assertEquals(listOf(7), volume.writes)
    }

    @Test fun cleanupRestoresAfterBothConfirmationReadsFail() {
        volume.failedReads = 2..3
        play()
        assertFalse(siren.active.value)
        assertEquals(1, players.single().releases)
        assertEquals(4, volume.reads)
        assertEquals(listOf(7, 2), volume.writes)
        assertEquals(2, volume.level)
    }

    @Test fun cleanupKeepsManualLevelAfterBothConfirmationReadsFail() {
        volume.failedReads = 2..3
        volume.beforeCleanupRead = { volume.level = 4 }
        play()
        assertEquals(4, volume.reads)
        assertEquals(listOf(7), volume.writes)
        assertEquals(4, volume.level)
    }

    @Test fun unreadableLevelDuringCleanupPreventsRestore() {
        volume.failedReads = 2..4
        play()
        assertEquals(4, volume.reads)
        assertEquals(listOf(7), volume.writes)
        assertEquals(7, volume.level)
    }

    @Test fun returningToMaximumRestoresOriginalLevel() {
        play()
        volume.level = 4
        volume.level = 7
        siren.stop()
        queue.drain()
        assertEquals(listOf(7, 2), volume.writes)
    }

    @Test fun ignoredOrDeniedWriteDoesNotClaimManualMaximum() {
        volume.ignored = true
        play()
        volume.ignored = false
        volume.level = 7
        siren.stop()
        queue.drain()
        assertEquals(7, volume.level)
        volume.level = 2
        volume.denied = true
        play()
        assertFalse(siren.active.value)
        assertEquals(1, players.last().releases)
        assertEquals(7, volume.level)
        assertEquals(listOf(7, 7), volume.writes)
    }

    @Test fun stopBeforeDispatchOrDuringPreparePreventsSound() {
        siren.start(3)
        siren.stop()
        queue.drain()
        assertTrue(players.isEmpty())
        next.preparing = { siren.stop() }
        play()
        assertTrue(volume.writes.isEmpty())
        assertEquals(0, players.single().starts)
        assertEquals(1, players.single().releases)
        assertFalse(siren.active.value)
        assertEquals(2, volume.level)
    }

    @Test fun latestStartOwnsCountdownEvenIfOldTimerRuns() {
        play()
        val stale = queue.timers.keys.single()
        siren.start(5)
        siren.start(9)
        stale.run()
        queue.drain()
        stale.run()
        assertEquals(1, players.single().starts)
        assertEquals(9000L, queue.timers.values.single())
        assertTrue(siren.active.value)
        queue.timers.keys.single().run()
        assertFalse(siren.active.value)
        assertEquals(2, volume.level)
    }

    @Test fun rejectedReplacementAndStopPreserveOriginalDeadline() {
        play()
        val deadline = queue.timers.keys.single()
        queue.rejectCommands = true
        siren.start(8)
        assertTrue(siren.active.value)
        siren.stop()
        assertTrue(siren.active.value)
        assertEquals(deadline, queue.timers.keys.single())
        deadline.run()
        assertFalse(siren.active.value)
        assertEquals(1, players.single().releases)
        assertEquals(2, volume.level)
    }

    @Test fun rejectedTimerEndsPlaybackImmediately() {
        queue.rejectTimers = true
        play()
        assertFalse(siren.active.value)
        assertEquals(1, players.single().releases)
        assertEquals(2, volume.level)
    }

    @Test fun shutdownStopsNowAndRejectsQueuedAndLateStarts() {
        play()
        siren.start(8)
        siren.shutdown()
        assertEquals(1, players.single().releases)
        assertEquals(2, volume.level)
        siren.start(3)
        queue.drain()
        assertEquals(1, players.size)
        assertTrue(queue.timers.isEmpty())
        assertFalse(siren.active.value)
    }
}

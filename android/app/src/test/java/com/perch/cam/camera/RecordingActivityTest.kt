package com.perch.cam.camera

import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.UploadStatus
import com.perch.cam.detection.SoundGate
import com.perch.cam.detection.SoundTarget
import com.perch.cam.util.RestartBackoff
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingActivityTest {
    private val live = CameraEngineState(isInitialized = true, isStreaming = true, motionDetected = true)
    private val state = MutableStateFlow(live)
    private var now = 31_000L
    private val activity = RecordingActivity<String>(state) { now }
    private val life = CameraLifetime(stopActivity = activity::stop) { _, _ -> error("unexpected retry") }
    private val clip = Segment("clip", 30_000, 30_000)
    private val file = CameraLifetime.FinalFile()
    private val session = IdleHold<String>()
    private val queued = mutableListOf<Runnable>()
    private val analyzer = activity.analyzerExecutor { queued.add(it) }

    private lateinit var source: RecordingActivity.Session

    private fun start() {
        life.resume()
        activity.start(clip, RecordMode.MOTION)
        source = checkNotNull(activity.session)
    }

    private fun rollover(betweenFiles: () -> Unit = {}): Segment<String> {
        clip.noteDuration(30_000_000_000L)
        activity.rollover()
        life.finalizeFile(file, file) { forceKeep ->
            val decision = session.onFinished(clip, RecordMode.MOTION, forceKeep)
            assertTrue(decision.save.isEmpty())
            assertTrue(decision.discard.isEmpty())
            assertNull(decision.privateLocal)
        }
        now = 60_000L
        betweenFiles()
        now = 60_100L
        val next = Segment("next", 60_000, 60_000)
        activity.start(next, RecordMode.MOTION)
        return next
    }

    private fun assertPreRoll(next: Segment<String>) {
        assertFalse(clip.hadActivity)
        assertTrue(state.value.isSavingClip)
        assertEquals(now, next.firstActivityMs)
        val decision = session.onFinished(next, RecordMode.MOTION)
        assertEquals(listOf(clip, next), decision.save)
        assertTrue(decision.discard.isEmpty())
        assertNull(decision.privateLocal)
    }

    @Test fun pendingPersonDetectionMarksNextFileAndKeepsQuietPreRoll() {
        start()
        lateinit var detect: () -> Unit
        analyzer.execute {
            val frame = activity.frameSession
            detect = { activity.onPerson(frame, seenNow = true) }
        }
        queued.single().run()
        val next = rollover()
        detect()
        assertTrue(next.hadPerson)
        assertPreRoll(next)
    }

    @Test fun queuedMotionFrameMarksNextFileAndKeepsQuietPreRoll() {
        start()
        analyzer.execute { activity.onMotion(activity.frameSession) }
        val next = rollover()
        queued.single().run()
        assertTrue(next.hadMotion)
        assertPreRoll(next)
    }

    @Test fun pendingSoundMarksNextFileAndKeepsQuietPreRollBeforeStartingCooldown() {
        start()
        val gate = SoundGate()
        val sound = checkNotNull(activity.captureEventClip(life))
        val next = rollover()
        assertEquals("Possible barking", gate.accept("Bark", 0.9f, now, sound))
        assertTrue(next.hadMotion)
        assertNull(gate.accept("Bow-wow", 0.9f, now + 1) { error("duplicate sound") })
        assertPreRoll(next)
    }

    @Test fun personAndSoundBetweenFilesTransferOnceWithoutChangingTheFinishedFile() {
        start()
        val gate = SoundGate()
        val sound = checkNotNull(activity.captureEventClip(life))
        val next = rollover {
            activity.onPerson(source, seenNow = true)
            assertEquals("Possible barking", gate.accept("Bark", 0.9f, now) {
                sound().also { assertEquals(SoundTarget.GAP, it) }
            })
            assertNull(gate.accept("Bow-wow", 0.9f, now + 1, activity.captureEventClip(life)))
            assertFalse(state.value.isSavingClip)
        }
        assertTrue(next.hadPerson)
        assertTrue(next.hadMotion)
        assertPreRoll(next)
        activity.rollover()
        val third = Segment("third", now, now)
        activity.start(third, RecordMode.MOTION)
        assertFalse(third.hadActivity)
        assertFalse(state.value.isSavingClip)
    }

    @Test fun pauseDuringRolloverDropsPendingActivityAndRetainedPeople() {
        start()
        val next = rollover {
            activity.onPerson(source, seenNow = true)
            activity.onMotion(source)
            life.pause()
            life.resume()
        }
        activity.onPerson(activity.session, seenNow = false)
        assertFalse(clip.hadActivity)
        assertFalse(next.hadActivity)
        assertFalse(state.value.isSavingClip)
    }

    @Test fun rolloverAndRetryShareTheGapCooldownWithoutSuppressingTheFirstRecordedSound() {
        lateinit var retry: () -> Unit
        val lifetime = CameraLifetime(stopActivity = activity::stop) { _, task ->
            retry = task
            val cancel: () -> Unit = {}
            cancel
        }
        lifetime.resume()
        activity.start(clip, RecordMode.MOTION)
        val gate = SoundGate()
        val sound = checkNotNull(activity.captureEventClip(lifetime))
        activity.rollover()
        val next = Segment("retry", now, now)
        val guard = RecordingStart(lifetime, RestartBackoff()) {}
        val handle = guard.attempt<Unit, Unit>(
            ownsAttempt = { true },
            prepare = {},
            enableAudio = { null },
            start = { _, _ ->
                assertEquals("Possible barking", gate.accept("Bark", 0.9f, now, sound))
                error("start failed")
            },
            rebind = { error("unexpected rebind") },
            retry = { activity.start(next, RecordMode.MOTION) }
        )
        assertNull(handle)
        activity.stop()
        assertTrue(lifetime.retryPending)
        val wait = checkNotNull(activity.captureEventClip(lifetime))
        assertNull(gate.accept("Bow-wow", 0.9f, now + 1, wait))
        assertEquals("Possible breaking sound", gate.accept("Shatter", 0.9f, now + 1, wait))
        retry()
        assertNull(gate.accept("Alarm", 0.9f, now + 2, wait))
        assertEquals(SoundTarget.STALE, sound())
        assertFalse(clip.hadActivity)
        assertFalse(next.hadActivity)
        assertEquals("Possible barking", gate.accept("Bow-wow", 0.9f, now + 2, activity.captureEventClip(lifetime)))
        assertTrue(next.hadMotion)
        assertNull(gate.accept("Bark", 0.9f, now + 3, activity.captureEventClip(lifetime)))
    }

    @Test fun storageCleanupAllowsAlertsButGapSamplesCannotMarkTheNextFile() {
        life.resume()
        lateinit var cleanup: CameraLifetime.Storage
        life.startStorage { owner ->
            cleanup = owner
            val cancel: () -> Unit = {}
            cancel
        }
        val gate = SoundGate()
        val gap = checkNotNull(activity.captureEventClip(life))
        assertEquals("Possible barking", gate.accept("Bark", 0.9f, now, gap))
        assertNull(gate.accept("Bow-wow", 0.9f, now + 1, gap))
        assertTrue(life.finishStorage(cleanup))
        activity.start(clip, RecordMode.MOTION)
        assertNull(gate.accept("Fire alarm", 0.9f, now + 2, gap))
        assertFalse(clip.hadActivity)
        assertEquals("Possible barking", gate.accept("Bark", 0.9f, now + 3, activity.captureEventClip(life)))
        assertTrue(clip.hadMotion)
    }

    @Test fun explicitPauseRejectsSoundIncludingAnOutstandingStorageWait() {
        val gate = SoundGate()
        life.resume()
        assertNull(activity.captureEventClip(life)) // No file, retry or storage work.
        life.startStorage { { } }
        val wait = checkNotNull(activity.captureEventClip(life))
        assertEquals("Possible alarm", gate.accept("Alarm", 0.9f, now, wait))
        assertNull(gate.accept("Fire alarm", 0.9f, now + 59_999, wait))
        assertEquals("Possible alarm", gate.accept("Car alarm", 0.9f, now + 60_000, wait))
        life.pause()
        assertNull(activity.captureEventClip(life))
        assertNull(gate.accept("Bark", 0.9f, now + 60_001, wait))
        life.resume()
        life.startStorage { { } }
        assertNull(gate.accept("Bark", 0.9f, now + 60_002, wait))
        assertEquals("Possible barking", gate.accept("Bark", 0.9f, now + 60_003, activity.captureEventClip(life)))
    }

    @Test fun explicitPauseRejectsInFlightSoundAndDoesNotSpendEitherCooldown() {
        start()
        val gate = SoundGate()
        val sound = checkNotNull(activity.captureEventClip(life))
        life.pause()
        val paused = activity.captureEventClip(life)
        assertNull(paused)
        assertNull(gate.accept("Alarm", 0.9f, now, paused))
        assertNull(gate.accept("Alarm", 0.9f, now, sound))
        assertFalse(clip.hadActivity)
        life.resume()
        life.startStorage { { } }
        assertEquals("Possible alarm", gate.accept("Alarm", 0.9f, now + 1, activity.captureEventClip(life)))
    }

    @Test fun rebindRejectsQueuedAndLateFramesAndPreservesTheRecordedSoundCooldown() {
        start()
        val gate = SoundGate()
        val sound = checkNotNull(activity.captureEventClip(life))
        analyzer.execute { activity.onMotion(activity.frameSession) }
        activity.onRebind()
        val next = Segment("other camera", now, now)
        activity.start(next, RecordMode.MOTION)
        analyzer.execute { activity.onPerson(activity.frameSession, seenNow = true) }
        queued.forEach { it.run() }
        assertNull(gate.accept("Bark", 0.9f, now, sound))
        assertFalse(clip.hadActivity)
        assertFalse(next.hadActivity)
        assertFalse(state.value.isSavingClip)
        val fresh = checkNotNull(activity.captureEventClip(life))
        assertEquals("Possible barking", gate.accept("Bark", 0.9f, now + 1, fresh))
        assertTrue(next.hadMotion)
    }

    private fun holdLeadIn(): Segment<String> {
        val previous = Segment("previous", 0, 0)
        previous.noteDuration(30_000_000_000L)
        session.onFinished(previous, RecordMode.MOTION)
        return previous
    }

    @Test fun pauseClearsOnlyRecordingStateBeforeCameraStopAndLeavesDetectionLive() = runBlocking {
        val enabled = PerchSettings(continuousRecording = true)
        life.observeRecording(
            flowOf(enabled, enabled.copy(continuousRecording = false)),
            start = {
                activity.start(clip, RecordMode.CONTINUOUS)
                source = checkNotNull(activity.session)
                assertTrue(state.value.isSavingClip)
                state.value = state.value.copy(isRecording = true, isRecordingAudio = true, currentRecordingSeconds = 9)
            },
            stop = {
                assertNull(activity.current)
                assertNull(activity.captureEventClip(life))
                assertEquals(live, state.value)
                activity.onMotion(source)
                activity.onPerson(source, seenNow = true)
            }
        )
        assertFalse(clip.hadActivity)
        assertEquals(live, state.value)
    }

    @Test fun pausedAndPrePauseFramesAndSoundCannotMarkEitherFileAfterResume() {
        start()
        val sound = checkNotNull(activity.captureEventClip(life))
        lateinit var detection: () -> Unit
        analyzer.execute {
            val source = activity.frameSession
            detection = {
                activity.onPerson(source, seenNow = true)
                activity.onMotion(source) // Delivery uses the same frame as person detection.
            }
        }
        queued.removeAt(0).run()
        analyzer.execute {
            assertSame(source, activity.frameSession)
            activity.onMotion(activity.frameSession)
        }
        life.pause()
        analyzer.execute {
            assertNull(activity.frameSession)
            activity.onMotion(activity.frameSession)
            activity.onPerson(activity.frameSession, seenNow = true)
        }
        val next = Segment("next", 30_000, 30_000) // Even identical timestamps must not match.
        life.resume()
        activity.start(next, RecordMode.MOTION)
        queued.forEach { it.run() }
        detection()
        val gate = SoundGate()
        assertNull(gate.accept("Bark", 0.9f, now, sound))
        assertNull(activity.frameSession)
        assertFalse(clip.hadActivity)
        assertFalse(next.hadActivity)
        assertSame(next, activity.current)
        assertFalse(state.value.isSavingClip)

        val fresh = checkNotNull(activity.captureEventClip(life))
        assertEquals("Possible barking", gate.accept("Bark", 0.9f, now + 1, fresh))
        assertTrue(next.hadMotion)
        assertTrue(state.value.isSavingClip)
    }

    @Test fun retainedPersonNeedsAFreshSightingInTheResumedFile() {
        start()
        activity.onPerson(source, seenNow = false)
        assertFalse(clip.hadPerson)
        assertFalse(state.value.isSavingClip)
        activity.onPerson(source, seenNow = true)
        assertTrue(clip.hadPerson)
        assertTrue(state.value.isSavingClip)
        now += 100
        activity.onPerson(source, seenNow = false)
        assertEquals(now, clip.lastActivityMs)
    }

    @Test fun pausePreservesConfirmedActivityAndItsLeadInEvenIfStopFails() {
        val previous = holdLeadIn()
        start()
        activity.onMotion(source)
        val confirmed = now
        life.pause()
        session.stop(awaitingFinalFile = true)
        assertFalse(file.tryStop { error("stop failed") })
        now += 15_000
        activity.onPerson(source, seenNow = true)
        assertFalse(clip.hadPerson)
        assertEquals(confirmed, clip.lastActivityMs)
        val saved = mutableListOf<Pair<String, UploadStatus>>()
        life.finalizeFile(file, file) { forceKeep ->
            session.onFinished(clip, RecordMode.MOTION, forceKeep).applyToFiles(
                save = { segment, status -> saved.add(segment.file to status) },
                discard = { error("lost confirmed activity") }
            )
        }
        assertEquals(listOf(previous.file to UploadStatus.PENDING, clip.file to UploadStatus.PENDING), saved)
    }

    @Test fun failedResumeDoesNotReopenPausedFileOrAuthorizeItsQuietLeadIn() {
        val previous = holdLeadIn()
        start()
        val sound = checkNotNull(activity.captureEventClip(life))
        life.pause()
        session.stop(awaitingFinalFile = true)
        life.resume() // No new handle yet.
        activity.onMotion(source)
        activity.onPerson(source, seenNow = true)
        assertEquals(SoundTarget.STALE, sound())
        val discarded = mutableListOf<String>()
        life.finalizeFile(file, file) { forceKeep ->
            session.onFinished(clip, RecordMode.MOTION, forceKeep).applyToFiles(
                save = { _, _ -> error("quiet recording saved") },
                discard = { discarded.add(it) }
            )
        }
        assertEquals(listOf(previous.file, clip.file), discarded)
        assertNull(activity.current)
        assertEquals(live, state.value)
    }

    @Test fun finalizeInsideAFailingPauseWaitsForTheStopResultAndRunsOnce() {
        start()
        life.pause()
        session.stop(awaitingFinalFile = true)
        val decisions = mutableListOf<IdleHold.Decision<String>>()
        assertFalse(file.tryStop {
            life.finalizeFile(file, file) { decisions.add(session.onFinished(clip, RecordMode.MOTION, it)) }
            assertTrue(decisions.isEmpty())
            error("stop failed")
        })
        life.finalizeFile(file, null) { error("duplicate finalization") }
        assertSame(clip, decisions.single().privateLocal)
    }

    @Test fun failedPauseStaysPrivateThroughShutdownInEitherCompletionOrder() {
        for (drainFirst in listOf(false, true)) {
            val activity = RecordingActivity<String>(state) { now }
            val life = CameraLifetime(stopActivity = activity::stop) { _, _ -> error("unexpected retry") }
            val file = CameraLifetime.FinalFile()
            val clip = Segment("quiet", 0, 0)
            life.resume()
            activity.start(clip, RecordMode.MOTION)
            val source = checkNotNull(activity.session)
            life.pause()
            assertFalse(file.tryStop { error("stop failed") })
            life.release()
            activity.onPerson(source, seenNow = true)
            if (drainFirst) file.onDrained(true)
            val saved = mutableListOf<UploadStatus>()
            life.finalizeFile(file, file) { forceKeep ->
                IdleHold<String>().onFinished(clip, RecordMode.MOTION, forceKeep).applyToFiles(
                    save = { _, status -> saved.add(status) },
                    discard = { error("lost recovered recording") }
                )
            }
            if (!drainFirst) file.onDrained(true)
            life.finalizeFile(file, null) { error("duplicate delivery") }
            assertEquals(listOf(UploadStatus.PRIVATE_LOCAL), saved)
            assertFalse(clip.hadActivity)
        }
    }

    @Test fun onlyLastFileWaitsForPendingVideoAtShutdownAndSoundCannotJoinTheDrain() {
        start()
        val sound = checkNotNull(activity.captureEventClip(life))
        analyzer.execute { activity.onPerson(activity.frameSession, seenNow = true) }
        life.release()
        session.stop(awaitingFinalFile = true)
        val saved = mutableListOf<String>()
        life.finalizeFile(file, file) { forceKeep ->
            assertFalse(forceKeep)
            saved.addAll(session.onFinished(clip, RecordMode.MOTION, forceKeep).save.map { it.file })
        }
        life.finalizeFile(file, null) { error("duplicate finalization") }
        val older = CameraLifetime.FinalFile()
        life.finalizeFile(older, file) { saved.add("older") }
        assertEquals(listOf("older"), saved)
        assertEquals(SoundTarget.STALE, sound())
        assertFalse(clip.hadMotion)
        queued.single().run()
        assertTrue(clip.hadPerson)
        assertEquals(live, state.value)
        activity.stop()
        file.onDrained(true)
        activity.onMotion(source)
        assertFalse(clip.hadMotion)
        assertEquals(listOf("older", clip.file), saved)
    }

    @Test fun timedOutWorkerCannotChangeThePrivateDecisionAfterShutdown() {
        start()
        analyzer.execute { activity.onMotion(activity.frameSession) }
        life.release()
        activity.stop()
        file.onDrained(false)
        queued.single().run()
        val decisions = mutableListOf<IdleHold.Decision<String>>()
        life.finalizeFile(file, file) { decisions.add(session.onFinished(clip, RecordMode.MOTION, it)) }
        assertSame(clip, decisions.single().privateLocal)
        assertFalse(clip.hadActivity)
        assertEquals(live, state.value)
    }
}

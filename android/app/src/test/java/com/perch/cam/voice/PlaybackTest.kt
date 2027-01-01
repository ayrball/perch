package com.perch.cam.voice

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTest {
    private var call: Long? = null

    @Test fun queuedAndAutomaticRequestsCannotStartDuringCall() = runTest {
        val queued = Playback(call) { call }
        call = 1L
        assertFalse(queued.allowed())
        assertFalse(Playback(null) { call }.allowed())
        assertFalse(queued.start { error("Queued playback started") })
    }

    @Test fun callStartingDuringPreparationBlocksLaunchBeforeObserverRuns() = runTest {
        val playback = Playback(null) { call }
        assertTrue(playback.allowed())
        call = 1L
        assertFalse(playback.start { error("Playback started during call") })
    }

    @Test fun interruptedPreparationCannotStartEvenAfterCallEnds() = runTest {
        val playback = Playback(null) { call }
        call = 1L
        playback.finished.complete(false)
        call = null
        assertFalse(playback.start { error("Stopped playback restarted") })
    }

    @Test fun explicitPlaybackIsAllowedOnlyInItsOwnCallWhileListening() = runTest {
        call = 1L
        val request = Playback(call) { call }
        assertTrue(request.allowed())
        assertTrue(request.start { request.finished.complete(true) })
        val queued = Playback(call) { call }
        call = 2L
        assertFalse(queued.start { error("Request carried over to another call") })
    }

    @Test fun staleSpeechCallbacksCannotFinishNewExplicitRequest() = runTest {
        val old = Playback(null) { call }
        call = 1L
        val current = Playback(call) { call }
        assertTrue(current.start {
            current.finishSpeech(old.id, true)
            current.finishSpeech(old.id, false)
            current.finishSpeech(null, true)
            assertFalse(current.finished.isCompleted)
            current.finishSpeech(current.id, true)
            true
        })
        val failed = Playback(call) { call }
        assertFalse(failed.start {
            failed.finishSpeech(failed.id, false)
            true
        })
    }
}

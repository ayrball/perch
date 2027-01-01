package com.perch.cam.ui

import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** Exercise request ownership without constructing an Android MediaPlayer. */
class VoicePlayerStateTest {
    private val saved = SavedMessage("new", "Greeting", null, 2)

    @Test fun recordingBlocksEvenAPreviouslyAllowedTap() = runBlocking {
        val messages = MessageListState { listOf(saved) }
        messages.refresh()
        assertTrue(messages.canPlay(saved.id, recording = false))
        var recording = false
        val tap = launch {
            messages.playIfAllowed(saved.id, recording) { error("Fetched audio while recording") }
        }
        recording = true
        tap.join()
        assertFalse(messages.canPlay(saved.id, recording = true))
        assertFalse(messages.canPlay(DRAFT_VOICE_KEY, recording = true))
    }

    @Test fun deletionStopsPendingPlaybackBeforeRefresh() = runBlocking {
        val player = VoicePlayer()
        var deleted = false
        val messages = MessageListState(player) {
            if (deleted) {
                assertNull(player.playing)
                emptyList()
            } else listOf(saved)
        }
        messages.refresh()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            player.play(saved.id) { awaitCancellation() }
        }
        messages.change(saved.id, {}) { deleted = true }
        assertFalse(messages.canPlay(saved.id, recording = false))
        pending.join()
        assertTrue(pending.isCancelled)
    }

    @Test fun refreshStopsOnlyMissingSavedAudio() = runBlocking {
        assertTrue(SavedMessage.ID.matches(saved.id))
        assertFalse(SavedMessage.ID.matches(DRAFT_VOICE_KEY))
        val player = VoicePlayer()
        var rows = listOf(saved)
        val messages = MessageListState(player) { rows }
        messages.refresh()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            player.play(saved.id) { awaitCancellation() }
        }
        messages.refresh()
        assertEquals(saved.id, player.playing)
        rows = emptyList()
        messages.refresh()
        assertNull(player.playing)
        pending.join()
        assertTrue(pending.isCancelled)

        val preview = launch(start = CoroutineStart.UNDISPATCHED) {
            player.play(DRAFT_VOICE_KEY) { awaitCancellation() }
        }
        rows = listOf(saved)
        messages.refresh()
        rows = emptyList()
        messages.refresh()
        assertEquals(DRAFT_VOICE_KEY, player.playing)
        preview.cancelAndJoin()
    }

    @Test fun stopRejectsLateAudio() = runBlocking {
        val player = VoicePlayer()
        val audio = CompletableDeferred<ByteArray>()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            player.play("draft") { withContext(NonCancellable) { audio.await() } }
        }
        assertEquals("draft", player.playing)
        player.stop()
        assertNull(player.playing)
        audio.complete(byteArrayOf(1))
        pending.join()
        assertTrue(pending.isCancelled)
        assertNull(player.playing)
    }

    @Test fun lateErrorCannotStopReplayOfSameKey() = runBlocking {
        val player = VoicePlayer()
        val finish = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            player.play("message") {
                withContext(NonCancellable) { finish.await() }
                throw IOException("late failure")
            }
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            player.play("message") { awaitCancellation() }
        }
        finish.complete(Unit)
        first.join()
        assertTrue(first.isCancelled)
        assertTrue(second.isActive)
        assertEquals("message", player.playing)
        second.cancelAndJoin()
        assertNull(player.playing)
    }

    @Test fun currentLoadFailureReachesCallerAndClearsKey() = runBlocking {
        val player = VoicePlayer()
        val failure = IOException("offline")
        try {
            player.play("camera") {
                assertEquals("camera", player.playing)
                throw failure
            }
            fail("Expected the load failure")
        } catch (e: IOException) {
            assertEquals(failure.message, e.message)
        }
        assertNull(player.playing)
    }
}

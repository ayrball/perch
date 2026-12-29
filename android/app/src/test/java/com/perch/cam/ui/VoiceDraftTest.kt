package com.perch.cam.ui

import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class VoiceDraftTest {
    private val audio = byteArrayOf(1, 2)
    private val draft = VoiceDraft(audio, 3).apply { name = " Door " }
    private val messages = MessageListState { emptyList() }
    private val unexpected: (String) -> Unit = { error("Unexpected confirmation") }
    private val blocked: suspend (String, ByteArray, Int) -> Unit = { _, _, _ -> error("Unexpected write") }

    @Test fun rejectedDraftSurvivesListDeletionAndConfirmsBeforeRefresh() = runBlocking {
        var rows = List(MessageStore.MAX_MESSAGES) { SavedMessage("$it", "Text", "Hello") }
        var stored = false
        val list = MessageListState {
            if (stored) throw IOException("offline")
            rows
        }
        val first = draft.editor!!
        draft.save(first, list, false, unexpected) { _, _, _ -> throw CameraHttpException(400) }
        assertNotNull(list.limitNote)
        assertEquals(list.limitNote, draft.problem)
        assertFalse(draft.uncertain)
        draft.save(first, list, false, unexpected, blocked)
        draft.hide(draft.editor!!)
        assertNull(draft.editor)
        list.change("0", {}) { rows = rows.drop(1) }
        draft.reopen()
        assertEquals(" Door ", draft.name)
        draft.save(draft.editor!!, list, false, { stored = true }) { name, data, seconds ->
            assertEquals("Door", name)
            assertSame(audio, data)
            assertEquals(3, seconds)
        }
        assertTrue(stored)
        assertNotNull(list.refreshProblem)
        draft.reopen()
        assertNull(draft.editor)
    }

    @Test fun uncertaintyRequiresExplicitRetryEvenAfterReopeningAndAnotherRejection() = runBlocking {
        for (failure in listOf(IOException("private address"), CameraHttpException(500))) {
            val voice = VoiceDraft(audio, 3)
            var writes = 0
            voice.save(voice.editor!!, messages, false, unexpected) { _, _, _ -> writes++; throw failure }
            assertTrue(voice.uncertain)
            assertFalse(voice.problem.orEmpty().contains("private address"))
            val old = voice.editor!!
            voice.hide(old)
            messages.refresh()
            voice.reopen()
            voice.save(old, messages, true, unexpected, blocked)
            voice.save(voice.editor!!, messages, false, unexpected, blocked)
            assertEquals(1, writes)
            voice.save(voice.editor!!, messages, true, unexpected) { name, _, _ ->
                assertEquals("Voice message", name)
                writes++
                throw CameraHttpException(400)
            }
            voice.save(voice.editor!!, messages, false, unexpected, blocked)
            assertEquals(2, writes)
        }
    }

    @Test fun cancellationReleasesBothGuardsAndPreservesTheDraft() = runBlocking {
        val editor = draft.editor!!
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            draft.save(editor, messages, false, unexpected) { _, _, _ -> awaitCancellation() }
        }
        draft.hide(editor)
        assertSame(editor, draft.editor)
        draft.save(editor, messages, false, unexpected, blocked)
        job.cancelAndJoin()
        assertFalse(messages.changing)
        assertFalse(draft.saving)
        assertTrue(draft.uncertain)
        assertEquals(" Door ", draft.name)
        draft.save(editor, messages, true, unexpected, blocked)
    }

    @Test fun disposalIgnoresLateSuccessAndStaleTaps() = runBlocking {
        val editor = draft.editor!!
        val release = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            draft.save(editor, messages, false, unexpected) { _, _, _ -> release.await() }
        }
        draft.dispose()
        release.complete(Unit)
        job.join()
        draft.reopen()
        assertNull(draft.editor)
        assertFalse(messages.changing)
        draft.save(editor, messages, true, unexpected, blocked)
    }
}

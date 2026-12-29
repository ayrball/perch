package com.perch.cam.ui

import androidx.compose.runtime.snapshots.Snapshot
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MessageListStateTest {
    private val text = SavedMessage("1", "Text", "synthetic private text")
    private val voice = SavedMessage("2", "Voice", null, 3)

    @Test fun confirmedSavesSurviveFailedRefreshWithoutRepeatingTheWrite() = runBlocking {
        for (message in listOf(text, voice)) {
            var writes = 0
            var confirmation: String? = null
            var offline = true
            val state = MessageListState {
                assertEquals("Stored.", confirmation)
                if (offline) throw IOException("synthetic private address")
                listOf(message)
            }
            state.change(null, { confirmation = it }) { writes++ }
            assertEquals("Could not refresh the message list.", state.refreshProblem)
            offline = false
            state.refresh()
            assertEquals(listOf(message), state.rows)
            assertNull(state.refreshProblem)
            assertEquals(1, writes)
        }
    }

    @Test fun confirmedRemovalHidesTheDeletedRowEvenWhenRefreshFails() = runBlocking {
        var offline = false
        val state = MessageListState {
            if (offline) throw IOException("synthetic private address")
            listOf(text, voice)
        }
        state.refresh()
        var confirmation: String? = null
        state.change(text.id, { confirmation = it }) { offline = true }
        assertEquals("Deleted.", confirmation)
        assertEquals(listOf(voice), state.rows)
        assertEquals("Could not refresh the message list.", state.refreshProblem)
    }

    @Test fun rejectedSaveChecksCapacityButStaleCountDoesNotBlockNextSave() = runBlocking {
        var rows = List(MessageStore.MAX_MESSAGES) { text.copy(id = it.toString()) }
        val state = MessageListState { rows }
        var confirmation: String? = null
        val rejected = CameraHttpException(400)
        try {
            state.change(null, { confirmation = it }) { throw rejected }
            error("Expected a rejected save")
        } catch (e: CameraHttpException) {
            assertSame(rejected, e)
        }
        assertNull(confirmation)
        assertEquals("The list holds ${MessageStore.MAX_MESSAGES} messages. Delete one to make room.", state.limitNote)
        rows = emptyList()
        state.change(null, { confirmation = it }) { rows = listOf(voice) }
        assertEquals("Stored.", confirmation)
        assertEquals(rows, state.rows)
        assertNull(state.limitNote)
    }

    @Test(timeout = 5_000) fun overlappingSubmissionsAreIgnoredDuringWriteAndRefresh() = runBlocking {
        val releaseWrite = CompletableDeferred<Unit>()
        val reading = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        val state = MessageListState {
            reading.complete(Unit)
            releaseRead.await()
            listOf(text)
        }
        var writes = 0
        var confirmations = 0
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            state.change(null, { confirmations++ }) { writes++; releaseWrite.await() }
        }
        assertTrue(state.changing)
        state.change(null, { confirmations++ }) { writes++; error("Duplicate write") }
        releaseWrite.complete(Unit)
        reading.await()
        assertTrue(state.changing)
        state.change(null, { confirmations++ }) { error("Voice dialog dismissed while busy") }
        releaseRead.complete(Unit)
        first.join()
        assertFalse(state.changing)
        assertEquals(1, writes)
        assertEquals(1, confirmations)
    }

    @Test fun unavailableListDropsStaleChoicesAndAllowsManualRecovery() = runBlocking {
        var failure: Exception? = IOException("private address")
        val state = MessageListState {
            failure?.let { throw it }
            listOf(voice)
        }
        state.refresh()
        assertTrue(state.shouldRetryRead)
        assertFalse(state.refreshProblem.orEmpty().contains("private address"))
        failure = null
        state.refresh()
        assertEquals(listOf(voice), state.rows)
        failure = CameraHttpException(500)
        state.refresh()
        assertTrue(state.rows.isNullOrEmpty())
        assertFalse(state.shouldRetryRead)
        assertTrue(state.refreshProblem.orEmpty().contains("storage", ignoreCase = true))
        failure = null
        state.refresh()
        assertEquals(listOf(voice), state.rows)
        assertNull(state.refreshProblem)
        assertFalse(state.shouldRetryRead)
    }

    @Test fun manualRetryAfterStorageFailureCanRecoverFromNetworkLoss() = runBlocking {
        var reads = 0
        val recovered = CompletableDeferred<Unit>()
        val state = MessageListState {
            when (++reads) {
                1 -> throw CameraHttpException(500)
                2 -> throw IOException("offline")
                else -> {
                    recovered.complete(Unit)
                    listOf(voice)
                }
            }
        }
        val watching = launch(start = CoroutineStart.UNDISPATCHED) { state.watch(10) }
        try {
            delay(60)
            assertEquals(1, reads)
            state.refresh()
            Snapshot.sendApplyNotifications()
            withTimeout(3000) { recovered.await() }
            assertEquals(3, reads)
            assertEquals(listOf(voice), state.rows)
        } finally {
            watching.cancelAndJoin()
        }
    }

    @Test fun storageErrorNeverConfirmsOrRepeatsAnUncertainChange() = runBlocking {
        for (id in listOf(null, voice.id)) {
            var writes = 0
            val state = MessageListState { listOf(voice) }
            state.refresh()
            try {
                state.change(id, { error("Unexpected confirmation") }) {
                    writes++
                    throw CameraHttpException(500)
                }
                error("Expected storage error")
            } catch (failure: CameraHttpException) {
                assertTrue(messageChangeError(failure).contains("refresh", ignoreCase = true))
            }
            assertEquals(1, writes)
            assertFalse(state.changing)
        }
        assertFalse(messageChangeError(IOException("private address")).contains("private address"))
    }

    @Test fun cancellationReleasesTheGuard() = runBlocking {
        val state = MessageListState { emptyList() }
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            state.change(null, { error("Unexpected confirmation") }) { awaitCancellation() }
        }
        assertTrue(state.changing)
        pending.cancelAndJoin()
        assertFalse(state.changing)
        var stored = false
        state.change(null, {}) { stored = true }
        assertTrue(stored)
    }

    @Test fun failedWriteReleasesTheGuard() {
        val state = MessageListState { listOf(text) }
        val failure = IOException("synthetic private address")
        assertSame(failure, assertThrows(IOException::class.java) {
            runBlocking { state.change(null, { error("Unexpected confirmation") }) { throw failure } }
        })
        assertFalse(state.changing)
        runBlocking { state.change(null, {}) {} }
        assertEquals(listOf(text), state.rows)
    }

    @Test fun cancelledRefreshPropagatesAndReleasesTheGuard() {
        val cancelled = CancellationException("cancelled")
        val state = MessageListState { throw cancelled }
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            runBlocking { state.change(null, {}) {} }
        })
        assertFalse(state.changing)
    }
}

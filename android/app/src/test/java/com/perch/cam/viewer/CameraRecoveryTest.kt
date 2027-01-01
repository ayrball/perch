package com.perch.cam.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRecoveryTest {
    private val row = """{"v":1,"id":"front","port":80,"token":"test-only","hosts":["localhost"]}"""
    private val valid = """{"cameras":[$row]}"""
    private val unreadable = readCameraSnapshot("saved") { "" }

    @Test fun oneReadPerEntryAndLaterSuccessReachesExistingCollectors() = runTest {
        val state = CameraListState(unreadable)
        val observed = async(start = CoroutineStart.UNDISPATCHED) { state.cameras.first { it.isNotEmpty() } }
        val caller = Thread.currentThread()
        var reads = 0
        val read: suspend () -> String? = {
            assertNotSame(caller, Thread.currentThread())
            reads++
            "saved"
        }
        state.retry(read) { "" }
        assertEquals(1, reads)
        assertSame(unreadable, state.snapshots.value)
        assertFalse(observed.isCompleted)

        state.retry(read) {
            assertNotSame(caller, Thread.currentThread())
            assertEquals("saved", it)
            valid
        }
        assertEquals(2, reads)
        assertTrue(state.snapshots.value.alerts.complete)
        assertEquals(listOf("front"), state.snapshots.value.alerts.ids)
        assertEquals(listOf("front"), observed.await().map { it.id })
    }

    @Test fun delayedReadCannotRestoreACameraRemovedAfterAnotherRecovery() = runTest {
        val state = CameraListState(unreadable)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stale = launch {
            state.retry({
                started.complete(Unit)
                release.await()
                "saved"
            }) { valid }
        }
        started.await()
        state.retry({ "saved" }) { valid }
        var writes = 0
        assertTrue(state.edit({ emptyList() }) { writes++ })
        val edited = state.snapshots.value
        release.complete(Unit)
        stale.join()
        assertSame(edited, state.snapshots.value)
        assertTrue(state.cameras.value.isEmpty())
        assertTrue(edited.alerts.ids.isEmpty())
        assertEquals(1, writes)
    }

    @Test fun failedReadsKeepEveryUsableCameraAndCleanupIdAndBlockWrites() = runTest {
        val partial = readCameraSnapshot("saved") { """{"cameras":[$row,{"id":"back"}]}""" }
        val state = CameraListState(partial)
        state.retry({ null }) { throw AssertionError() }
        state.retry({ throw IllegalStateException() }) { valid }
        state.retry({ "saved" }) { throw IllegalStateException() }
        for (decoded in listOf("", """{"cameras":[null]}""", """{"cameras":[]}""", valid)) {
            state.retry({ "saved" }) { decoded }
            assertSame(partial, state.snapshots.value)
            assertEquals(listOf("front"), state.cameras.value.map { it.id })
            assertEquals(listOf("front", "back"), state.snapshots.value.alerts.ids)
            assertFalse(state.edit({ emptyList() }) { throw AssertionError("Unexpected write") })
        }
    }

    @Test fun completeRetryRestoresMissingPairingWithoutLosingKnownTags() = runTest {
        val partial = readCameraSnapshot("saved") { """{"cameras":[$row,{"id":"back"}]}""" }
        val state = CameraListState(partial)
        val other = row.replace("front", "back")
        state.retry({ "saved" }) { """{"cameras":[$row,$other]}""" }
        assertTrue(state.snapshots.value.alerts.complete)
        assertEquals(partial.alerts.ids, state.snapshots.value.alerts.ids)
        assertEquals(listOf("front", "back"), state.cameras.value.map { it.id })
    }

    @Test fun cancellationDuringDecryptionDiscardsEvenACompleteResult() = runTest {
        val state = CameraListState(unreadable)
        val attempt = launch {
            val job = coroutineContext.job
            state.retry({ "saved" }) {
                job.cancel()
                valid
            }
        }
        attempt.join()
        assertTrue(attempt.isCancelled)
        assertSame(unreadable, state.snapshots.value)
        assertTrue(state.cameras.value.isEmpty())
        state.retry({ "saved" }) { valid }
        assertTrue(state.snapshots.value.alerts.complete)
    }

    @Test fun cancellationFromReaderPropagates() = runTest {
        val state = CameraListState(unreadable)
        val attempt = launch { state.retry({ throw CancellationException() }) { valid } }
        attempt.join()
        assertTrue(attempt.isCancelled)
        assertSame(unreadable, state.snapshots.value)
    }

    @Test fun healthyListsIncludingFirstInstallSkipPreferencesAndDecryption() = runTest {
        for (stored in listOf(null, """{"cameras":[]}""", valid)) {
            val initial = readCameraSnapshot(stored) { it }
            val state = CameraListState(initial)
            state.retry({ throw AssertionError("Unexpected read") }) { throw AssertionError("Unexpected decrypt") }
            assertSame(initial, state.snapshots.value)
        }
    }
}

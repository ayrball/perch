package com.perch.cam.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveRetirementTest {
    private val clips = listOf(DriveClip("a", 10L, 1L), DriveClip("b", 20L, 2L))
    private val calls = mutableListOf<String>()

    @Test fun retiresEachClipBeforeDeletingIt() = runBlocking {
        val result = retireThenDelete(clips, { true },
            retire = { calls.add("retire $it") },
            delete = { calls.add("delete ${it.id}"); true }
        )
        assertTrue(result)
        assertEquals(listOf("retire a", "delete a", "retire b", "delete b"), calls)
    }

    @Test fun retirementFailurePropagatesAndStopsCleanup() = runBlocking {
        val failure = IllegalStateException("Retirement failed")
        val thrown = runCatching {
            retireThenDelete(clips, { true },
                retire = { calls.add("retire $it"); throw failure },
                delete = { calls.add("delete ${it.id}"); true }
            )
        }.exceptionOrNull()
        assertSame(failure, thrown)
        assertEquals(listOf("retire a"), calls)
    }

    @Test fun staleBeforeRetirementDoesNothing() = runBlocking {
        val result = retireThenDelete(clips, { false },
            retire = { error("Unexpected retirement") },
            delete = { error("Unexpected deletion") }
        )
        assertFalse(result)
    }

    @Test fun staleDuringRetirementPreventsDeletion() = runBlocking {
        var current = true
        val result = retireThenDelete(clips, { current },
            retire = { calls.add("retire $it"); current = false },
            delete = { error("Unexpected deletion") }
        )
        assertFalse(result)
        assertEquals(listOf("retire a"), calls)
    }

    @Test fun cancellationDuringRetirementPreventsDeletion() {
        val thrown = runCatching {
            runBlocking {
                retireThenDelete(clips, { true },
                    retire = {
                        calls.add("retire $it")
                        currentCoroutineContext().cancel()
                    },
                    delete = { calls.add("delete ${it.id}"); true }
                )
            }
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertEquals(listOf("retire a"), calls)
    }

    @Test fun failedDeletionStopsBeforeNextRetirement() = runBlocking {
        val result = retireThenDelete(clips, { true },
            retire = { calls.add("retire $it") },
            delete = { calls.add("delete ${it.id}"); false }
        )
        assertFalse(result)
        assertEquals(listOf("retire a", "delete a"), calls)
    }
}

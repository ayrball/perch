package com.perch.cam.camera

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SegmentIndexTest {
    private val waits = mutableListOf<Long>()
    private val recordWait: suspend (Long) -> Unit = { waits.add(it) }

    @Test
    fun positiveIdNeedsNoLookupOrWait() = runBlocking {
        assertTrue(indexSegment({ 1L }, { throw AssertionError("Unexpected lookup") }, recordWait))
        assertTrue(waits.isEmpty())
    }

    @Test
    fun retriesNonpositiveIdsAndExceptionsOnSchedule() = runBlocking {
        var inserts = 0
        val indexed = indexSegment(
            insert = {
                when (++inserts) {
                    1 -> -1L
                    2 -> 0L
                    3 -> error("Locked")
                    else -> 42L
                }
            },
            known = { false },
            delay = recordWait
        )
        assertTrue(indexed)
        assertEquals(4, inserts)
        assertEquals(listOf(1_000L, 3_000L, 10_000L), waits)
    }

    @Test
    fun stopsAfterFourFailedInserts() = runBlocking {
        var inserts = 0
        assertFalse(indexSegment({ inserts++; -1L }, { false }, recordWait))
        assertEquals(4, inserts)
        assertEquals(listOf(1_000L, 3_000L, 10_000L), waits)
    }

    @Test
    fun refreshFailureAfterCommitNeverDuplicatesRow() = runBlocking {
        val paths = mutableListOf<String>()
        val path = "/recordings/segment.mp4"
        val indexed = indexSegment(
            insert = {
                paths.add(path)
                error("Refresh failed")
            },
            known = { path in paths },
            delay = recordWait
        )
        assertTrue(indexed)
        assertEquals(listOf(path), paths)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun confirmsAmbiguousFinalInsert() = runBlocking {
        var inserts = 0
        assertTrue(indexSegment({ inserts++; 0L }, { inserts == 4 }, recordWait))
        assertEquals(4, inserts)
    }

    @Test
    fun rechecksPathAfterWaitBeforeInserting() = runBlocking {
        var inserts = 0
        assertTrue(indexSegment({ inserts++; -1L }, { waits.isNotEmpty() }, recordWait))
        assertEquals(1, inserts)
        assertEquals(listOf(1_000L), waits)
    }

    @Test
    fun failedLookupsNeverPermitAnotherInsert() = runBlocking {
        var inserts = 0
        assertFalse(indexSegment({ inserts++; error("Locked") }, { error("Unavailable") }, recordWait))
        assertEquals(1, inserts)
        assertEquals(listOf(1_000L, 3_000L, 10_000L), waits)
    }

    @Test
    fun resumesOnlyAfterLookupConfirmsAbsence() = runBlocking {
        var inserts = 0
        val indexed = indexSegment(
            insert = { if (++inserts == 1) -1L else 2L },
            known = {
                if (waits.size < 2) error("Unavailable")
                false
            },
            delay = recordWait
        )
        assertTrue(indexed)
        assertEquals(2, inserts)
        assertEquals(listOf(1_000L, 3_000L), waits)
    }

    @Test
    fun propagatesCancellationFromEveryCallback() {
        val cancelled = CancellationException("Stopped")
        fun checkCancellation(action: suspend () -> Boolean) {
            try {
                runBlocking { action() }
                fail("Expected cancellation")
            } catch (e: CancellationException) {
                assertSame(cancelled, e)
            }
        }
        checkCancellation { indexSegment({ throw cancelled }, { false }, recordWait) }
        checkCancellation { indexSegment({ -1L }, { throw cancelled }, recordWait) }
        checkCancellation { indexSegment({ -1L }, { false }, { throw cancelled }) }
        assertTrue(waits.isEmpty())
    }
}

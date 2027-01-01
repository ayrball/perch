package com.perch.cam.camera

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.CompletableFuture

@OptIn(ExperimentalCoroutinesApi::class)
class CameraProviderFutureTest {
    private val setups = mutableListOf<String>()
    private var requests = 0
    private var warnings = 0

    private fun TestScope.start(vararg futures: CompletableFuture<String>): CameraLifetime {
        val life = CameraLifetime { wait, retry ->
            val job = launch {
                delay(wait)
                retry()
            }
            val cancel: () -> Unit = { job.cancel() }
            cancel
        }
        life.acquireProviderFuture(
            scope = this,
            request = { futures[(requests++).coerceAtMost(futures.lastIndex)] },
            onFirstFailure = { warnings++ },
            onSetupFailure = { error("unexpected setup failure") },
            ready = { setups.add(it) }
        )
        runCurrent()
        return life
    }

    @Test fun timeoutWaitsForBackoffAndOnlyTheReplacementCanSetUp() = runTest {
        val old = CompletableFuture<String>()
        val current = CompletableFuture<String>()
        val life = start(old, current)
        life.pause()
        advanceTimeBy(30_000L)
        assertEquals(0, warnings)
        runCurrent()
        assertEquals(1, warnings)
        advanceTimeBy(1_000L)
        assertEquals(1, requests)
        runCurrent()
        assertEquals(2, requests)
        old.complete("stale")
        advanceTimeBy(500L)
        assertEquals(0, setups.size)
        current.complete("ready")
        advanceTimeBy(60_000L)
        assertEquals(listOf("ready"), setups)
        assertFalse(life.canStartRecording)
    }

    @Test fun completionDuringBackoffAvoidsReplacement() = runTest {
        val future = CompletableFuture<String>()
        start(future)
        advanceTimeBy(30_500L)
        future.complete("late")
        advanceTimeBy(600L)
        assertEquals(1, requests)
        assertEquals(listOf("late"), setups)
    }

    @Test fun cachedPendingFutureStopsAtThreeRequestsAndStillCompletesOnce() = runTest {
        val cached = CompletableFuture<String>()
        start(cached)
        advanceTimeBy(63_000L)
        assertEquals(2, requests)
        runCurrent()
        assertEquals(3, requests)
        advanceTimeBy(600_000L)
        assertEquals(3, requests)
        assertEquals(1, warnings)
        assertFalse(cached.isCancelled)
        cached.complete("late")
        advanceTimeBy(5_000L)
        assertEquals(listOf("late"), setups)
    }

    @Test fun reportedFailureAfterTimeoutBudgetStillRetries() = runTest {
        val cached = CompletableFuture<String>()
        start(cached, cached, cached, CompletableFuture.completedFuture("ready"))
        advanceTimeBy(64_000L)
        cached.completeExceptionally(IllegalStateException())
        advanceTimeBy(4_000L)
        assertEquals(3, requests)
        runCurrent()
        assertEquals(4, requests)
        assertEquals(listOf("ready"), setups)
    }

    @Test fun releaseStopsPollingWithoutCancellingTheSharedFuture() = runTest {
        var polls = 0
        val pending = object : CompletableFuture<String>() {
            override fun isDone(): Boolean {
                polls++
                return super.isDone()
            }
        }
        val life = start(pending)
        advanceTimeBy(100_000L)
        val beforeStop = polls
        life.release()
        advanceTimeBy(5_000L)
        assertEquals(beforeStop, polls)
        assertFalse(pending.isCancelled)
        pending.complete("after stop")
        advanceTimeBy(60_000L)
        assertEquals(3, requests)
        assertEquals(0, setups.size)
    }
}

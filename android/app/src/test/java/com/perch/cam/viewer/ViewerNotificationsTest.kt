package com.perch.cam.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ViewerNotificationsTest {
    @Test fun forbiddenOrRecoveredCameraWaitsForWarningToFinishBeforeRemoval() = runTest {
        val grace = AlertWarningGrace()
        var attempts = 0
        val warning = launch {
            try {
                ViewerNotifications.offline(grace) {
                    attempts++
                    error("temporary failure")
                }
            } finally {
                // Stay in cleanup beyond the retry deadline.
                withContext(NonCancellable) { delay(31_000) }
            }
        }
        runCurrent()
        grace.afterCatchUp()
        val removals = mutableListOf<Long>()
        val cleanup = launch {
            ViewerNotifications.clearWarning(warning, grace) {
                assertTrue(warning.isCompleted)
                removals.add(currentTime)
            }
        }
        runCurrent()
        assertTrue(warning.isCancelled)
        assertFalse(warning.isCompleted)
        assertTrue(removals.isEmpty())
        grace.awaitCurrentAttempt()
        assertEquals(0L, currentTime)
        cleanup.join()
        assertEquals(listOf(31_000L), removals)
        assertEquals(1, attempts)
    }

    @Test fun noPendingWarningStillEndsGraceAndRemovesExistingNotice() = runTest {
        val grace = AlertWarningGrace()
        grace.afterCatchUp()
        var removals = 0
        ViewerNotifications.clearWarning(null, grace) { removals++ }
        grace.awaitCurrentAttempt()
        assertEquals(0L, currentTime)
        assertEquals(1, removals)
    }

    @Test fun successfulWarningDoesNotRepeat() = runTest {
        var posts = 0
        ViewerNotifications.offline(AlertWarningGrace()) { posts++ }
        assertEquals(1, posts)
        assertEquals(0L, currentTime)
    }

    @Test fun retryWaitsForNewGraceAndPostsOnlyOnceSuccessfully() = runTest {
        val grace = AlertWarningGrace()
        val times = mutableListOf<Long>()
        val warning = launch {
            ViewerNotifications.offline(grace) {
                times.add(currentTime)
                if (times.size == 1) error("temporary failure")
            }
        }
        runCurrent()
        grace.afterCatchUp()
        advanceTimeBy(31_000)
        assertEquals(listOf(0L), times)
        grace.finishAttempt()
        warning.join()
        assertEquals(listOf(0L, 31_000L), times)
    }

    @Test fun recoveryBeforeRetryCancelsTheWarning() = runTest {
        var attempts = 0
        val warning = launch {
            ViewerNotifications.offline(AlertWarningGrace()) {
                attempts++
                error("temporary failure")
            }
        }
        advanceTimeBy(29_999)
        assertTrue(warning.isActive)
        warning.cancelAndJoin()
        advanceTimeBy(30_000)
        assertEquals(1, attempts)
    }

    @Test fun deniedWarningDoesNotRetry() = runTest {
        var attempts = 0
        ViewerNotifications.offline(AlertWarningGrace()) {
            attempts++
            throw SecurityException()
        }
        assertEquals(1, attempts)
        assertEquals(0L, currentTime)
    }

    @Test fun repeatedFailureStopsAfterOneRetry() = runTest {
        val times = mutableListOf<Long>()
        ViewerNotifications.offline(AlertWarningGrace()) {
            times.add(currentTime)
            error("unavailable")
        }
        assertEquals(listOf(0L, 30_000L), times)
    }

    @Test fun failedStatusAndOfflineWarningLeaveMonitoringRunning() = runBlocking {
        val calls = mutableListOf<String>()
        ViewerNotifications.optional {
            calls.add("status")
            throw SecurityException()
        }
        launch {
            ViewerNotifications.optional {
                calls.add("offline")
                throw IllegalArgumentException()
            }
        }.join()
        ViewerNotifications.optional { calls.add("next status") }
        assertEquals(listOf("status", "offline", "next status"), calls)
    }

    @Test fun failedResumeNoticeCannotPreventStopAfterForegroundFailure() {
        val calls = mutableListOf<String>()
        val started = ViewerNotifications.start(
            foreground = { throw SecurityException() },
            blocked = { calls.add("blocked"); error("notice failed") },
            stop = { calls.add("stop") },
            cancelResume = { fail() }
        )
        assertFalse(started)
        assertEquals(listOf("blocked", "stop"), calls)
    }

    @Test fun failedResumeCancellationKeepsSuccessfulStart() {
        var attempted = false
        assertTrue(ViewerNotifications.start(
            foreground = {},
            blocked = { fail() },
            stop = { fail() },
            cancelResume = { attempted = true; throw SecurityException() }
        ))
        assertTrue(attempted)
    }

    @Test fun lookupAndStatusFailuresStillReleaseWakeLock() {
        val calls = mutableListOf<String>()
        ViewerNotifications.shutdown(
            clearOffline = { calls.add("lookup"); throw SecurityException() },
            release = { calls.add("release") },
            cancelStatus = { calls.add("status"); error("cancel failed") }
        )
        assertEquals(listOf("lookup", "release", "status"), calls)
    }

    @Test fun oneFailedCancellationDoesNotSkipOtherCameras() {
        val attempted = mutableListOf<Int>()
        ViewerNotifications.shutdown(
            clearOffline = {
                for (id in 1..2) ViewerNotifications.optional {
                    attempted.add(id)
                    if (id == 1) throw SecurityException()
                }
            },
            release = {},
            cancelStatus = {}
        )
        assertEquals(listOf(1, 2), attempted)
    }

    @Test fun cancellationAndErrorsPropagateAfterRelease() {
        for (failure in listOf(CancellationException(), AssertionError())) {
            var released = false
            val result = runCatching {
                ViewerNotifications.shutdown(
                    clearOffline = { throw failure },
                    release = { released = true },
                    cancelStatus = {}
                )
            }
            assertSame(failure, result.exceptionOrNull())
            assertTrue(released)
        }
    }
}

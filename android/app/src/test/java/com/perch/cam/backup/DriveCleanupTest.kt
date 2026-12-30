package com.perch.cam.backup

import androidx.work.ListenableWorker.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveCleanupTest {
    private val events = mutableListOf<String>()
    private val lock = Any()
    private var current = true
    private val auth = DriveResult.AuthRequired(null)

    private fun fake(
        quota: DriveResult<DriveQuota?> = DriveResult.Success(DriveQuota(100, 100)),
        clips: DriveResult<List<DriveClip>> = DriveResult.Success(
            listOf(DriveClip("a", 10, 0), DriveClip("b", 10, 1))
        ),
        deletion: DriveResult<Unit> = DriveResult.Success(Unit)
    ) = DriveCleanup(
        days = 1, gb = 0, current = { current },
        fetchQuota = { events.add("quota"); quota },
        recordQuota = { events.add("save quota") },
        list = { events.add("list"); clips },
        retire = { events.add("retire $it") },
        delete = { events.add("delete ${it.id}"); deletion }
    )

    private suspend fun DriveCleanup.finishRun(uploadFailed: Boolean = false) = finish(
        uploadFailed, 0,
        recordCleanup = { events.add("cleanup $it") },
        needsAuth = {
            stopForDriveAuth({ current }, lock,
                recordNeedsAuth = { events.add("sign in") },
                notify = { events.add("notify") }
            )
        }
    )

    @Test fun emptyQueueListRequiresSignInAndSkipsQuota() = runBlocking {
        assertEquals(Result.success(), fake(clips = auth).finishRun())
        assertEquals(listOf("list", "sign in", "notify"), events)
    }

    @Test fun deletionRequiresSignInAndStopsBeforeSecondRetirement() = runBlocking {
        assertEquals(Result.success(), fake(deletion = auth).finishRun())
        assertEquals(listOf("list", "retire a", "delete a", "sign in", "notify"), events)
    }

    @Test fun finalQuotaRequiresSignInEvenWithoutUploadsOrExpiredClips() = runBlocking {
        val cleanup = fake(quota = auth, clips = DriveResult.Success(emptyList()))
        assertEquals(Result.success(), cleanup.finishRun())
        assertEquals(listOf("list", "cleanup true", "quota", "sign in", "notify"), events)
    }

    @Test fun finalQuotaSignInOverridesPendingRetry() = runBlocking {
        assertEquals(Result.success(), fake(quota = auth).finishRun(uploadFailed = true))
        assertEquals(listOf("cleanup false", "quota", "sign in", "notify"), events)
    }

    @Test fun quotaRecoveryReturnsAuthInsteadOfFullAndNeverResends() = runBlocking {
        suspend fun checkRecovery(cleanup: DriveCleanup, expected: List<String>) {
            events.clear()
            val result = cleanup.uploadWithQuotaRecovery {
                events.add("upload")
                DriveResult.QuotaExceeded(20)
            }
            assertSame(auth, result)
            assertEquals(expected, events)
        }
        val start = listOf("upload", "quota")
        checkRecovery(fake(quota = auth), start)
        val listed = start + listOf("save quota", "list")
        checkRecovery(fake(clips = auth), listed)
        checkRecovery(fake(deletion = auth), listed + listOf("retire a", "delete a"))
    }

    @Test fun ordinaryCleanupFailureStillRetries() = runBlocking {
        assertEquals(Result.retry(), fake(clips = DriveResult.Failed("offline")).finishRun())
        assertEquals(listOf("list", "cleanup false", "quota", "save quota"), events)
    }

    @Test fun signInChecksWritesAndNotifiesUnderTheSameLock() = runBlocking {
        val result = stopForDriveAuth(
            current = {
                assertTrue(Thread.holdsLock(lock))
                events.add("check")
                true
            },
            statusLock = lock,
            recordNeedsAuth = {
                assertTrue(Thread.holdsLock(lock))
                events.add("sign in")
            },
            notify = {
                assertTrue(Thread.holdsLock(lock))
                events.add("notify")
            }
        )
        assertEquals(Result.success(), result)
        assertEquals(listOf("check", "sign in", "check", "notify"), events)
    }

    @Test fun staleAtWriteOrNotificationSuppressesRemainingEffects() = runBlocking {
        for (validAtWrite in listOf(false, true)) {
            current = validAtWrite
            val result = stopForDriveAuth(
                current = {
                    if (events.isEmpty()) assertTrue(Thread.holdsLock(lock))
                    current
                },
                statusLock = lock,
                recordNeedsAuth = { events.add("sign in"); current = false },
                notify = { error("Stale notification") }
            )
            assertEquals(Result.success(), result)
            assertEquals(if (validAtWrite) listOf("sign in") else emptyList(), events)
        }
    }

    @Test fun cancellationDuringGuardPreventsWrite() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                stopForDriveAuth({ cancel(); true }, lock,
                    recordNeedsAuth = { events.add("sign in") },
                    notify = { events.add("notify") }
                )
            }
        }
        assertTrue(events.isEmpty())
    }
}

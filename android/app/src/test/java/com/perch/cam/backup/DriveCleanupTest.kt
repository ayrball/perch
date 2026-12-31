package com.perch.cam.backup

import androidx.work.ListenableWorker.Result
import com.perch.cam.data.PerchSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        deletion: DriveResult<Unit> = DriveResult.Success(Unit),
        valid: () -> Boolean = { current }
    ) = DriveCleanup(
        days = 1, gb = 0, current = valid, statusLock = lock,
        fetchQuota = { assertFalse(Thread.holdsLock(lock)); events.add("quota"); quota },
        recordQuota = { assertTrue(Thread.holdsLock(lock)); events.add("save quota") },
        list = { assertFalse(Thread.holdsLock(lock)); events.add("list"); clips },
        retire = { assertFalse(Thread.holdsLock(lock)); events.add("retire $it") },
        delete = { assertFalse(Thread.holdsLock(lock)); events.add("delete ${it.id}"); deletion }
    )

    private suspend fun DriveCleanup.finishRun(uploadFailed: Boolean = false) = finish(
        uploadFailed, 0,
        recordCleanup = { assertTrue(Thread.holdsLock(lock)); events.add("cleanup $it") },
        needsAuth = {
            stopForDriveAuth({ current }, lock,
                recordNeedsAuth = { events.add("sign in") },
                notify = { events.add("notify") }
            )
        }
    )

    // Return the old snapshot once, as if disconnect cleared the store just after the check.
    private fun disconnectAfter(event: String): () -> Boolean = {
        val snapshot = current
        if (snapshot && events.lastOrNull() == event) {
            assertFalse(Thread.holdsLock(lock))
            synchronized(lock) { current = false }
        }
        snapshot
    }

    @Test fun disconnectBeforeCleanupWriteStopsFinalRefresh() = runBlocking {
        val cleanup = fake(clips = DriveResult.Success(emptyList()), valid = disconnectAfter("list"))
        assertEquals(Result.success(), cleanup.finishRun())
        assertEquals(listOf("list"), events)
    }

    @Test fun disconnectBeforeFinalQuotaWriteDropsOldUsageAndRetry() = runBlocking {
        val cleanup = fake(valid = disconnectAfter("quota"))
        assertEquals(Result.success(), cleanup.finishRun(uploadFailed = true))
        assertEquals(listOf("cleanup false", "quota"), events)
    }

    @Test fun disconnectBeforeRecoveryQuotaWriteStopsBeforeListing() = runBlocking {
        val cleanup = fake(valid = disconnectAfter("quota"))
        val full = DriveResult.QuotaExceeded(20)
        assertSame(full, cleanup.uploadWithQuotaRecovery { events.add("upload"); full })
        assertEquals(listOf("upload", "quota"), events)
    }

    private val connected = PerchSettings(
        googleDriveConnected = true, googleDriveAccount = "first", autoUpload = true, wifiOnly = true
    )

    @Test fun unknownNetworkBeforeHealthyWriteStillClearsWarningThenRetries() = runBlocking {
        val guard = DriveSessions(lock).start({ connected }) {
            assertFalse(Thread.holdsLock(lock))
            events.add("probe")
            null
        }
        val proceed = canContinueAfterAttempt(DriveResult.Success("id"), guard, lock,
            recordHealthy = { assertTrue(Thread.holdsLock(lock)); events.add("healthy") },
            cancel = { assertTrue(Thread.holdsLock(lock)); events.add("cancel") }
        )
        assertFalse(proceed)
        assertEquals(listOf("healthy", "cancel", "probe"), events)
        assertEquals(Result.retry(), guard.finish(Result.success(), 0))
    }

    @Test fun networkLostAfterHealthyWriteDoesNotPreventCancellation() = runBlocking {
        var network: Boolean? = true
        val guard = DriveSessions(lock).start({ connected }) { events.add("probe"); network }
        assertFalse(canContinueAfterAttempt(DriveResult.Success("id"), guard, lock,
            recordHealthy = { events.add("healthy"); network = null },
            cancel = { events.add("cancel") }
        ))
        assertEquals(listOf("healthy", "cancel", "probe"), events)
        assertEquals(Result.retry(), guard.finish(Result.success(), 0))
    }

    @Test fun onlyCommittedSuccessReportsBeforeTheSingleNetworkCheck() = runBlocking {
        val guard = DriveSessions(lock).start({ connected }) { events.add("probe"); true }
        val outcomes = listOf(
            null, DriveResult.Failed("offline"), DriveResult.QuotaExceeded(20),
            DriveResult.AuthRequired(null), DriveResult.Success("id")
        )
        for (result in outcomes) {
            events.clear()
            assertTrue(canContinueAfterAttempt(result, guard, lock,
                recordHealthy = { events.add("healthy") },
                cancel = { events.add("cancel") }
            ))
            val expected = if (result is DriveResult.Success) listOf("healthy", "cancel", "probe") else listOf("probe")
            assertEquals(expected, events)
        }
    }

    @Test fun sameAccountReconnectAndReauthorizationInvalidateOldRuns() = runBlocking {
        for (disconnect in listOf(true, false)) {
            val sessions = DriveSessions(lock)
            var latest = connected
            val old = sessions.start({ latest }) { true }
            val pendingRetry = sessions.start({ latest }) { null }
            assertTrue(old.current())
            assertFalse(pendingRetry.current())
            if (disconnect) sessions.replace {
                assertTrue(Thread.holdsLock(lock))
                latest = connected.copy(googleDriveConnected = false, googleDriveAccount = "")
            }
            sessions.replace {
                assertTrue(Thread.holdsLock(lock))
                latest = connected
            }
            assertFalse(canContinueAfterAttempt(DriveResult.Success("id"), old, lock,
                recordHealthy = { error("Old status") },
                cancel = { error("Old cancel") }
            ))
            assertFalse(old.canClaim())
            assertEquals(Result.success(), pendingRetry.finish(Result.success(), 0))
            assertTrue(sessions.start({ latest }) { true }.current())
        }
    }

    @Test fun sessionChangeDuringSettingsReadCannotValidateOldSnapshot() {
        val sessions = DriveSessions(lock)
        var starting = true
        val guard = sessions.start({
            if (starting) {
                assertTrue(Thread.holdsLock(lock))
            } else {
                assertFalse(Thread.holdsLock(lock))
                sessions.replace { }
            }
            connected
        }) { error("Stale session must stop before the probe") }
        starting = false
        assertFalse(guard.current())
    }

    @Test fun successfulCleanupRefreshesQuota() = runBlocking {
        val cleanup = fake(clips = DriveResult.Success(emptyList()))
        assertEquals(Result.success(), cleanup.finishRun())
        assertEquals(listOf("list", "cleanup true", "quota", "save quota"), events)
    }

    @Test fun unknownNetworkBeforeNotificationStillUsesBoundedRetry() = runBlocking {
        for (attempt in listOf(7, 8)) {
            var network: Boolean? = true
            val guard = BackupRunGuard(connected, { connected }) { network }
            assertTrue(guard.current())
            val completed = writeDriveStatus(guard::current, lock, { network = null }) {
                error("Unexpected notification")
            }
            assertFalse(completed)
            val expected = if (attempt == 7) Result.retry() else Result.success()
            assertEquals(expected, guard.finish(Result.success(), attempt))
        }
    }

    @Test fun accountSwitchAfterOuterCheckBlocksWriteAndNotification() = runBlocking {
        var account = "first"
        val valid = { account == "first" }
        assertTrue(valid())
        synchronized(lock) { account = "second" }
        assertFalse(writeDriveStatus(valid, lock, { error("Stale write") }, notify = { error("Stale post") }))
    }

    @Test fun cancellationAfterWriteSuppressesNotificationCancel() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                val guard = DriveSessions(lock).start({ connected }) { true }
                canContinueAfterAttempt(DriveResult.Success("id"), guard, lock, { events.add("healthy"); cancel() }) {
                    events.add("cancel")
                }
            }
        }
        assertEquals(listOf("healthy"), events)
    }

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

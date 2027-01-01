package com.perch.cam.backup

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker.Result
import com.perch.cam.data.PerchSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BackupDatabaseRecoveryInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "backup_recovery_" + UUID.randomUUID()
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val store = BackupStatusStore(prefs)
    private val start = PerchSettings(
        autoUpload = true, googleDriveConnected = true, googleDriveAccount = "first",
        cameraId = "camera", cameraName = "Porch", wifiOnly = true, driveKeepDays = 10
    )

    @After fun tearDown() {
        context.deleteSharedPreferences(name)
    }

    @Test fun queueFailureIsPrivateAndEmptyRetryClearsWarning() = runBlocking {
        val tags = setOf(BackupScheduler.IMMEDIATE_WORK_TAG)
        val result = withBackupDatabaseRecovery(0, { true }, { store }) {
            shouldSkipImmediateBackup(tags, 0) { throw SQLiteException("/private/example.db") }
            error("Queue count should stop this pass")
        }
        assertEquals(Result.retry(), result)
        assertEquals("Drive cleanup could not finish.", store.status.value.lastError)
        assertFalse(prefs.all.toString().contains("/private/example.db"))

        val next = BackupStatusStore(prefs)
        val healthy = withBackupDatabaseRecovery(1, { true }, { next }) {
            assertFalse(shouldSkipImmediateBackup(tags, 1) { 0 })
            next.recordCleanup(success = true)
            Result.success()
        }
        assertEquals(Result.success(), healthy)
        assertEquals(BackupStatus(), BackupStatusStore(prefs).status.value)
    }

    @Test fun cleanupStopsBeforeFailedClipAndNeverRepeatsDeletion() = runBlocking {
        val deleted = mutableListOf<String>()
        val result = withBackupDatabaseRecovery(7, { true }, { store }) {
            retireThenDelete(
                listOf(DriveClip("first", 1, 0), DriveClip("second", 1, 0)),
                current = { true },
                retire = { if (it == "second") throw SQLiteException() },
                delete = { deleted.add(it.id) }
            )
            error("Retirement should stop this pass")
        }
        assertEquals(Result.retry(), result)
        assertEquals(listOf("first"), deleted)
    }

    @Test fun statusWriteFailureAtLimitKeepsExistingErrors() = runBlocking {
        for (record in listOf(store::recordError, store::recordNeedsAuth, store::recordDriveFull)) {
            store.clear()
            record()
            val before = store.status.value
            val result = withBackupDatabaseRecovery(8, { true }, { store }) {
                throw SQLiteException("Simulated status update failure")
            }
            assertEquals(Result.success(), result)
            assertEquals(before, BackupStatusStore(prefs).status.value)
        }
    }

    @Test fun staleAccountSettingsOrNetworkPreventReportingAndRetry() = runBlocking {
        for ((latest, network) in listOf(
            start.copy(googleDriveAccount = "second") to true,
            start.copy(driveKeepDays = 1) to true,
            start.copy(autoUpload = false) to true,
            start to false,
            start to null
        )) {
            val result = withBackupDatabaseRecovery(
                0, { BackupRunPolicy.allows(start, latest, network) }, { store }
            ) { throw SQLiteException() }
            assertEquals(Result.success(), result)
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test fun accountChangeDuringStatusLookupPreventsWarningAndRetry() = runBlocking {
        var latest = start
        val result = withBackupDatabaseRecovery(0, { BackupRunPolicy.allows(start, latest, true) }, {
            latest = start.copy(googleDriveAccount = "second")
            store.clear()
            store
        }) { throw SQLiteException() }
        assertEquals(Result.success(), result)
        assertFalse(prefs.contains("last_error"))
        assertEquals(BackupStatus(), BackupStatusStore(prefs).status.value)
    }

    @Test fun cancellationDuringStatusLookupPreventsWarning() = runBlocking {
        try {
            coroutineScope {
                withBackupDatabaseRecovery(0, { true }, {
                    cancel()
                    store
                }) { throw SQLiteException() }
            }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertFalse(prefs.contains("last_error"))
            assertEquals(BackupStatus(), BackupStatusStore(prefs).status.value)
        }
    }

    @Test fun cancellationDuringSecondCurrentCheckPreventsWarning() = runBlocking {
        var checks = 0
        try {
            coroutineScope {
                withBackupDatabaseRecovery(0, {
                    checks++
                    if (checks == 2) cancel()
                    true
                }, { store }) { throw SQLiteException() }
                fail("Recovery returned after cancellation")
            }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(2, checks)
            assertFalse(prefs.contains("last_error"))
            assertEquals(BackupStatus(), store.status.value)
        }
    }

    @Test fun networkLossDuringStatusLookupPreventsWarningAndRetry() = runBlocking {
        var connected = true
        val result = withBackupDatabaseRecovery(0, { connected }, {
            connected = false
            store
        }) { throw SQLiteException() }
        assertEquals(Result.success(), result)
        assertFalse(prefs.contains("last_error"))
    }

    @Test fun networkLossAfterWarningStopsRetry() = runBlocking {
        val result = withBackupDatabaseRecovery(0, { !prefs.contains("last_error") }, { store }) {
            throw SQLiteException()
        }
        assertTrue(prefs.contains("last_error"))
        assertEquals(Result.success(), result)
    }

    @Test fun cancellationWinsOverDatabaseFailure() = runBlocking {
        try {
            coroutineScope {
                withBackupDatabaseRecovery(0, { true }, { store }) {
                    cancel()
                    throw SQLiteException()
                }
            }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertTrue(prefs.all.isEmpty())
        }
    }
}

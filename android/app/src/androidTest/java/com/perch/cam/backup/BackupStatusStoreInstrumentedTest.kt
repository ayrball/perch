package com.perch.cam.backup

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BackupStatusStoreInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test_backup_status_${UUID.randomUUID()}"
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val diskFile = File(context.applicationInfo.dataDir, "shared_prefs/$name.xml")

    private class MigrationPrefs(
        private val delegate: SharedPreferences,
        private val simulateOutage: Boolean = false
    ) : SharedPreferences by delegate {
        val secondAttempt = CountDownLatch(1)
        val resume = CountDownLatch(1)
        private val finished = CountDownLatch(1)
        private var attempts = 0
        private var onMain = false
        private var committed = false

        // During the outage, apply changes memory only. Keep the latest edit for recovery.
        private var memoryError = delegate.getString("last_error", null)
        private var pending: SharedPreferences.Editor? = null

        override fun getString(key: String?, defValue: String?): String? =
            if (simulateOutage && key == "last_error") memoryError ?: defValue
            else delegate.getString(key, defValue)

        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return object : SharedPreferences.Editor by editor {
                private var writesError = false
                private var error: String? = null

                override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                    if (key == "last_error") {
                        writesError = true
                        error = value
                    }
                    editor.putString(key, value)
                    return this
                }

                override fun apply() {
                    if (!simulateOutage) return editor.apply()
                    if (writesError) memoryError = error
                    pending = editor
                }

                override fun commit(): Boolean {
                    // Stop the test coroutine if the real test file also fails to write.
                    if (finished.count == 0L) throw CancellationException("Test migration finished")
                    attempts++
                    if (Looper.myLooper() == Looper.getMainLooper()) onMain = true
                    if (simulateOutage && attempts <= 2) {
                        if (attempts == 2) {
                            secondAttempt.countDown()
                            resume.await(5, TimeUnit.SECONDS)
                        }
                        return false
                    }
                    committed = (pending?.commit() != false) && editor.commit()
                    finished.countDown()
                    return committed
                }
            }
        }

        fun awaitCommit(expectedAttempts: Int) {
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertTrue(committed)
            assertFalse(onMain)
            assertEquals(expectedAttempts, attempts)
        }
    }

    @After fun tearDown() {
        context.deleteSharedPreferences(name)
    }

    @Test fun firstReadReplacesOnlyLegacyError() {
        assertTrue(prefs.edit()
            .putString("last_error", "Example upload detail")
            .putBoolean("needs_auth", true)
            .putBoolean("drive_full", false)
            .putLong("quota_used", 12L)
            .putLong("quota_total", 50L)
            .putLong("last_sync", 123L)
            .commit())
        val expected = prefs.all.toMutableMap()
        val migration = MigrationPrefs(prefs)
        val store = BackupStatusStore(migration)

        assertEquals(expected + ("last_error" to "Backup failed"), prefs.all)
        assertEquals(
            BackupStatus(needsAuth = true, quotaUsedBytes = 12L, quotaTotalBytes = 50L,
                lastSyncMillis = 123L, lastError = "Backup failed"),
            store.status.value
        )
        migration.awaitCommit(1)
        val xml = diskFile.readText()
        assertTrue(xml.contains("Backup failed"))
        assertFalse(xml.contains("Example upload detail"))
    }

    @Test fun migrationPersistsAfterApplyAndTwoCommitsFail() {
        checkMigrationRecovery(clearDuringOutage = false)
    }

    @Test fun migrationDoesNotRestoreErrorClearedDuringOutage() {
        checkMigrationRecovery(clearDuringOutage = true)
    }

    private fun checkMigrationRecovery(clearDuringOutage: Boolean) {
        assertTrue(prefs.edit().putString("last_error", "Example detail").commit())
        val migration = MigrationPrefs(prefs, simulateOutage = true)
        val store = BackupStatusStore(migration)
        try {
            assertTrue(migration.secondAttempt.await(5, TimeUnit.SECONDS))
            assertEquals("Backup failed", store.status.value.lastError)
            assertEquals("Backup failed", migration.getString("last_error", null))
            assertTrue(diskFile.readText().contains("Example detail"))
            if (clearDuringOutage) store.clear()
        } finally {
            migration.resume.countDown()
        }
        migration.awaitCommit(3)
        val xml = diskFile.readText()
        assertFalse(xml.contains("Example detail"))
        if (clearDuringOutage) {
            assertEquals(BackupStatus(), store.status.value)
            assertFalse(prefs.contains("last_error"))
            assertFalse(xml.contains("last_error"))
        } else {
            assertEquals("Backup failed", prefs.getString("last_error", null))
            assertTrue(xml.contains("Backup failed"))
        }
    }

    @Test fun cleanupSuccessClearsOnlyCleanupFailureAcrossRestarts() {
        val store = BackupStatusStore(prefs)
        store.update { it.copy(lastSyncMillis = 123L, quotaUsedBytes = 12L, quotaTotalBytes = 50L) }
        val before = store.status.value
        store.recordCleanup(success = false)
        assertEquals("Drive cleanup could not finish.", prefs.getString("last_error", null))
        val reopened = BackupStatusStore(prefs)
        assertEquals(before.copy(lastError = "Drive cleanup could not finish."), reopened.status.value)
        reopened.recordCleanup(success = true)
        assertFalse(prefs.contains("last_error"))
        assertEquals(before, BackupStatusStore(prefs).status.value)
    }

    @Test fun cleanupNeverReplacesOrClearsOtherFailures() {
        val store = BackupStatusStore(prefs)
        for (record in listOf(store::recordError, store::recordNeedsAuth, store::recordDriveFull)) {
            store.clear()
            record()
            val before = store.status.value
            store.recordCleanup(success = false)
            assertEquals(before, store.status.value)
            store.recordCleanup(success = true)
            assertEquals(before, BackupStatusStore(prefs).status.value)
        }
    }

    @Test fun nonCleanupFailuresUseTheSameTextUntilRecovery() {
        val store = BackupStatusStore(prefs)
        assertEquals(BackupStatus(), store.status.value)
        assertFalse(prefs.contains("last_error"))

        fun assertFailure() {
            assertEquals("Backup failed", prefs.getString("last_error", null))
            assertEquals("Backup failed", store.status.value.lastError)
        }

        store.update { it.copy(lastError = "Example failure detail") }
        assertFailure()
        store.clear()
        assertFalse(prefs.contains("last_error"))
        store.recordError()
        assertFailure()
        store.recordNeedsAuth()
        assertFailure()
        store.recordDriveFull()
        assertFailure()
        store.recordQuota(DriveQuota(12L, null))
        assertEquals(
            BackupStatus(needsAuth = true, driveFull = true, quotaUsedBytes = 12L, lastError = "Backup failed"),
            BackupStatusStore(prefs).status.value
        )

        store.recordHealthy()
        assertFalse(prefs.contains("last_error"))
        val healthy = BackupStatusStore(prefs).status.value
        assertTrue(healthy.lastSyncMillis > 0L)
        assertEquals(BackupStatus(quotaUsedBytes = 12L, lastSyncMillis = healthy.lastSyncMillis), healthy)
    }
}

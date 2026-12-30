package com.perch.cam.backup

import androidx.work.ListenableWorker.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class BackupDatabaseRecoveryTest {
    @Test fun retryStopsAtEight() {
        assertEquals(Result.retry(), boundedBackupRetry(0))
        assertEquals(Result.retry(), boundedBackupRetry(7))
        assertEquals(Result.success(), boundedBackupRetry(8))
        assertEquals(Result.success(), boundedBackupRetry(9))
    }

    @Test fun cancellationAndNonDatabaseFailuresPropagateUnchanged() {
        for (failure in listOf(CancellationException(), IllegalStateException())) {
            val thrown = assertThrows(RuntimeException::class.java) {
                runBlocking {
                    withBackupDatabaseRecovery(0, { error("Unexpected check") }, { error("Unexpected status") }) {
                        throw failure
                    }
                }
            }
            assertSame(failure, thrown)
        }
    }
}

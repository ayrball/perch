package com.perch.cam.backup

import com.perch.cam.data.UploadStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmediateBackupTest {
    private val immediate = setOf(BackupScheduler.IMMEDIATE_WORK_TAG)
    private val periodic = setOf(BackupScheduler.PERIODIC_WORK_TAG)

    @Test fun firstImmediateRunSkipsAnEmptyQueue() = runBlocking {
        assertTrue(shouldSkipImmediateBackup(immediate, 0) { 0 })
    }

    @Test fun pendingClipsNeedAnUpload() = runBlocking {
        assertFalse(shouldSkipImmediateBackup(immediate, 0) {
            if (it == UploadStatus.PENDING) 1 else 0
        })
    }

    @Test fun stuckUploadsNeedRecoveryEvenWithoutPendingClips() = runBlocking {
        assertFalse(shouldSkipImmediateBackup(immediate, 0) {
            if (it == UploadStatus.UPLOADING) 1 else 0
        })
    }

    @Test fun retryStillRunsCleanupAfterTheQueueDrains() = runBlocking {
        assertFalse(shouldSkipImmediateBackup(immediate, 1) { 0 })
    }

    @Test fun periodicAndUnknownJobsKeepCleanupEvenWithAnEmptyQueue() = runBlocking {
        assertFalse(shouldSkipImmediateBackup(periodic, 0) { 0 })
        assertFalse(shouldSkipImmediateBackup(setOf("unknown"), 0) { 0 })
        assertFalse(shouldSkipImmediateBackup(immediate + periodic, 0) { 0 })
    }
}

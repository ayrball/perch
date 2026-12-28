package com.perch.cam.backup

import com.perch.cam.data.UploadStatus

/** Retries can still owe Drive cleanup even after every upload succeeded. */
internal suspend fun shouldSkipImmediateBackup(
    tags: Set<String>,
    runAttemptCount: Int,
    countByStatus: suspend (UploadStatus) -> Int
): Boolean =
    runAttemptCount == 0 &&
        BackupScheduler.IMMEDIATE_WORK_TAG in tags &&
        BackupScheduler.PERIODIC_WORK_TAG !in tags &&
        countByStatus(UploadStatus.PENDING) == 0 &&
        countByStatus(UploadStatus.UPLOADING) == 0

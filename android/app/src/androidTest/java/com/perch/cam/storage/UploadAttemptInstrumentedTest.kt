package com.perch.cam.storage

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.backup.BackupRunPolicy
import com.perch.cam.backup.DriveResult
import com.perch.cam.backup.DriveTransferGuard
import com.perch.cam.backup.StaleDriveTransferException
import com.perch.cam.data.PerchSettings
import com.perch.cam.backup.runUploadAttempt
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.RecordingDao
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

/** Exercise the worker's transitions without a Google account or network requests. */
@RunWith(AndroidJUnit4::class)
class UploadAttemptInstrumentedTest {
    private val dao = InMemoryRecordingDao()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "upload-test-${System.nanoTime()}").apply { check(mkdir()) }
    private val file = File.createTempFile("upload-test-", ".mp4", dir).apply { writeText("sample") }
    private val clip = dao.add(RecordingItem(
        filePath = file.absolutePath, fileName = file.name, durationSeconds = 1,
        fileSizeBytes = file.length(), uploadStatus = UploadStatus.PENDING
    ))

    @After fun cleanup() { dir.deleteRecursively() }

    private fun nextClip(): RecordingItem {
        val next = File(dir, "second.mp4").apply { writeText("second") }
        return dao.add(clip.copy(filePath = next.absolutePath, fileName = next.name,
            createdAtTimestamp = clip.createdAtTimestamp + 1))
    }

    private fun assertPending() {
        assertEquals(UploadStatus.PENDING, dao.get(clip.id).uploadStatus)
        assertNull(dao.get(clip.id).driveFileId)
    }

    @Test fun switchingToWifiOnlyOnMeteredDataLeavesTheClipForTheNextRun() = runBlocking {
        val start = PerchSettings(autoUpload = true, googleDriveConnected = true,
            googleDriveAccount = "test@example.invalid", cameraId = "test-camera", wifiOnly = false)
        var latest = start
        var unmetered = false
        val current = { BackupRunPolicy.allows(start, latest, unmetered) }
        var sentParts = 0
        val result = runUploadAttempt(dao, clip, current, {
            val guard = DriveTransferGuard(currentCoroutineContext(), current)
            try {
                guard.checkpoint()
                sentParts++
                latest = start.copy(wifiOnly = true)
                guard.checkpoint()
                error("The second part must wait for an unmetered connection")
            } catch (_: StaleDriveTransferException) {
                DriveResult.Failed("Paused")
            }
        }, { error("unexpected receipt") })
        assertNull(result)
        assertEquals(1, sentParts)
        assertPending()
        assertTrue(file.isFile)
        assertNull(runUploadAttempt(dao, clip, current, { error("Metered retry") }, {}))
        unmetered = true
        runUploadAttempt(dao, clip, current, { DriveResult.Success("retry") }, {})
        assertEquals("retry", dao.get(clip.id).driveFileId)
    }

    @Test fun cancellationDuringClaimCannotStrandTheClip() = runBlocking {
        val claimed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = object : RecordingDao by dao {
            override suspend fun updateUploadStatus(id: Long, status: UploadStatus, driveId: String?) {
                dao.updateUploadStatus(id, status, driveId)
                if (status == UploadStatus.UPLOADING) {
                    claimed.complete(Unit)
                    release.await()
                }
            }
        }
        val job = launch {
            runUploadAttempt(slow, clip, { true }, { error("sent after cancellation") }, { error("unexpected receipt") })
        }
        try {
            withTimeout(5_000) { claimed.await() }
            job.cancel()
        } finally {
            release.complete(Unit)
        }
        job.join()
        assertPending()
    }

    @Test fun cancellationDuringTransferRequeuesAndAllowsRetry() = runBlocking {
        val sending = CompletableDeferred<Unit>()
        val job = launch {
            runUploadAttempt(dao, clip, { true }, {
                sending.complete(Unit)
                awaitCancellation()
            }, { error("unexpected receipt") })
        }
        withTimeout(5_000) { sending.await() }
        assertEquals(UploadStatus.UPLOADING, dao.get(clip.id).uploadStatus)
        job.cancelAndJoin()
        assertPending()
        var acknowledged = false
        runUploadAttempt(dao, clip, { true }, { DriveResult.Success("retry") }, {
            assertEquals("retry", dao.get(clip.id).driveFileId)
            acknowledged = true
        })
        assertTrue(acknowledged)
    }

    @Test fun verifiedSuccessSurvivesCancellationAtTheReturnBoundary() = runBlocking {
        val job = launch {
            runUploadAttempt(dao, clip, { true }, {
                currentCoroutineContext().cancel()
                DriveResult.Success("saved")
            }, {})
        }
        job.join()
        assertEquals(UploadStatus.UPLOADED, dao.get(clip.id).uploadStatus)
        assertEquals("saved", dao.get(clip.id).driveFileId)
    }

    @Test fun acknowledgementFailureDoesNotBlockLaterClips() = runBlocking {
        val next = nextClip()
        for (item in listOf(clip, next)) {
            val id = "verified-${item.id}"
            val result = runUploadAttempt(dao, item, { true }, { DriveResult.Success(id) }, {
                if (item == clip) throw IOException("receipt")
            })
            assertEquals(DriveResult.Success(id), result)
            assertEquals(UploadStatus.UPLOADED, dao.get(item.id).uploadStatus)
            assertEquals(id, dao.get(item.id).driveFileId)
        }
    }

    @Test fun networkErrorsAndConsentFailuresDoNotLoseTheClip() = runBlocking {
        val outcomes = listOf(DriveResult.Failed("offline"), DriveResult.AuthRequired(null), DriveResult.QuotaExceeded())
        for (result in outcomes) {
            assertEquals(result, runUploadAttempt(dao, clip, { true }, { result }, { error("unexpected receipt") }))
            assertPending()
        }
        val error = runCatching {
            runUploadAttempt(dao, clip, { true }, { throw IOException("offline") }, {})
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertPending()
    }

    @Test fun claimFailureAfterTheDatabaseWriteReleasesTheClip() = runBlocking {
        val broken = object : RecordingDao by dao {
            override suspend fun updateUploadStatus(id: Long, status: UploadStatus, driveId: String?) {
                dao.updateUploadStatus(id, status, driveId)
                if (status == UploadStatus.UPLOADING) throw IOException("refresh failed")
            }
        }
        val failure = runCatching {
            runUploadAttempt(broken, clip, { true }, { error("claim failed") }, {})
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertPending()
    }

    @Test fun anOldAccountCannotReportAQuotaErrorAfterSettingsChange() = runBlocking {
        var current = true
        val outcome = runUploadAttempt(dao, clip, { current }, {
            current = false
            DriveResult.QuotaExceeded()
        }, {})
        assertNull(outcome)
        assertPending()
    }

    @Test fun verifiedUploadAfterSettingsChangeIsRecordedWithoutReportingToTheNewAccount() = runBlocking {
        var current = true
        var acknowledged = false
        val outcome = runUploadAttempt(dao, clip, { current }, {
            current = false
            DriveResult.Success("old-account")
        }, { acknowledged = true })
        assertNull(outcome)
        assertTrue(acknowledged)
        assertEquals(UploadStatus.UPLOADED, dao.get(clip.id).uploadStatus)
        assertEquals("old-account", dao.get(clip.id).driveFileId)
    }

    @Test fun staleQueueEntryDoesNotOverwriteACompletedUpload() = runBlocking {
        dao.updateUploadStatus(clip.id, UploadStatus.UPLOADED, "already-saved")
        assertNull(runUploadAttempt(dao, clip, { true }, { error("duplicate upload") }, {}))
        assertEquals("already-saved", dao.get(clip.id).driveFileId)
    }

    @Test fun missingFileNeverStartsATransfer() = runBlocking {
        assertTrue(file.delete())
        assertNull(runUploadAttempt(dao, clip, { true }, { error("missing file") }, {}))
        assertEquals(UploadStatus.FAILED, dao.get(clip.id).uploadStatus)
    }

    @Test fun settingsChangedDuringClaimCancelTheSend() = runBlocking {
        val stillCurrent = { dao.get(clip.id).uploadStatus == UploadStatus.PENDING }
        assertNull(runUploadAttempt(dao, clip, stillCurrent, { error("settings changed") }, {}))
        assertPending()
    }

    @Test fun cleanupUnderPressureSkipsTheOldestClipDuringTransfer() = runBlocking {
        val next = nextClip()
        val volume = object : File(dir.absolutePath) {
            override fun getUsableSpace() = StorageBudget.FLOOR_BYTES - 1
        }
        val retention = RetentionManager(dao, PerchPreferences(context), volume)
        withTimeout(5_000) {
            runUploadAttempt(dao, clip, { true }, {
                assertEquals(1, retention.enforce().deletedFiles)
                assertTrue(file.exists())
                assertTrue(!File(next.filePath).exists())
                assertTrue(dao.get(clip.id).localAvailable)
                DriveResult.Success("saved")
            }, {})
        }
        assertEquals("saved", dao.get(clip.id).driveFileId)
    }

    @Test fun transferDoesNotBlockRetentionOrAllowASecondClaim() = runBlocking {
        withTimeout(5_000) {
            runUploadAttempt(dao, clip, { true }, {
                RetentionManager.retireDriveCopy(dao, "another-file")
                assertNull(runUploadAttempt(dao, clip, { true }, { error("duplicate") }, {}))
                assertEquals(UploadStatus.UPLOADING, dao.get(clip.id).uploadStatus)
                DriveResult.Success("saved")
            }, {})
        }
        assertEquals("saved", dao.get(clip.id).driveFileId)
    }
}

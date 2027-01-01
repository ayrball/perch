package com.perch.cam.ui

import com.perch.cam.data.RecordingItem
import com.perch.cam.data.RecordingSummary
import com.perch.cam.data.UploadStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ClipSummaryTest {
    @Test fun loadingIsDistinctFromAnEmptyHistory() {
        val loading: RecordingSummary? = null
        assertEquals("…", loading.backupLabel)
        val empty = RecordingSummary.of(emptyList())
        assertEquals(RecordingSummary(null, 0, 0, 0L), empty)
        assertEquals("All saved", empty.backupLabel)
    }

    @Test fun olderClipsStillCountBeyondTheVisibleThousand() {
        val recent = List(1000) { clip(UploadStatus.UPLOADED).copy(id = it.toLong()) }
        val older = clip(UploadStatus.FAILED).copy(
            id = 1000L, createdAtTimestamp = 10L, startedAtTimestamp = 90_000L, fileSizeBytes = 3_000_000_000L
        )
        val items = recent + older + older.copy(id = 1001L, uploadStatus = UploadStatus.PRIVATE_LOCAL) +
            older.copy(id = 1002L, uploadStatus = UploadStatus.UPLOADING)
        val summary = RecordingSummary.of(items)
        assertEquals(RecordingSummary(120_000L, 1, 2, 9_000_100_000L, uploaded = 1000), summary)
        assertEquals("1 to save", summary.backupLabel)
    }

    @Test fun missingLegacyClipStillSetsLastEndButAddsNoBytesOrWaiting() {
        val missing = clip(UploadStatus.PENDING).copy(localAvailable = false)
        val uploaded = clip(UploadStatus.UPLOADED).copy(startedAtTimestamp = 1_000L)
        assertEquals(RecordingSummary(50_000L, 0, 0, 100L, uploaded = 1), RecordingSummary.of(listOf(missing, uploaded)))
    }

    private fun clip(status: UploadStatus) = RecordingItem(
        filePath = "/recordings/clip.mp4",
        fileName = "clip.mp4",
        durationSeconds = 30,
        fileSizeBytes = 100,
        createdAtTimestamp = 50_000L,
        driveFileId = if (status == UploadStatus.UPLOADED) "Drive_1-ok" else null,
        uploadStatus = status
    )

    @Test fun retiredFailuresAndInvalidDriveCopiesStayLocalOnly() {
        val uploaded = clip(UploadStatus.UPLOADED)
        val invalid = listOf(null, "", "bad/id", "id\u0000suffix", "a".repeat(201))
        val local = invalid.map { uploaded.copy(driveFileId = it) } + clip(UploadStatus.FAILED)
        val valid = listOf(uploaded.copy(driveFileId = "x"), uploaded.copy(driveFileId = "a".repeat(200)))
        val summary = RecordingSummary.of(local + valid)
        assertEquals(RecordingSummary(50_000L, 0, 6, 800L, uploaded = 2), summary)
        assertEquals("6 local only", summary.backupLabel)
    }

    @Test fun validDriveCopiesStillCountAfterLocalRemoval() {
        val remote = clip(UploadStatus.UPLOADED).copy(localAvailable = false)
        val invalid = remote.copy(driveFileId = "id\u0000suffix")
        val failed = remote.copy(uploadStatus = UploadStatus.FAILED)
        val summary = RecordingSummary.of(listOf(remote, invalid, failed))
        assertEquals(RecordingSummary(50_000L, 0, 0, 0L, uploaded = 1), summary)
        assertEquals("All saved", summary.backupLabel)
    }

    @Test fun missingFilesNeverCountAsWaitingOrLocalOnly() {
        val missing = UploadStatus.values().map { clip(it).copy(localAvailable = false, driveFileId = null) }
        assertEquals(RecordingSummary(50_000L, 0, 0, 0L), RecordingSummary.of(missing))
    }

    @Test fun privateClipsDoNotWaitForBackup() {
        val privateClip = clip(UploadStatus.PRIVATE_LOCAL)
        val summary = RecordingSummary.of(listOf(privateClip, privateClip.copy(id = 2), clip(UploadStatus.UPLOADED)))
        assertEquals(0, summary.waiting)
        assertEquals(2, summary.localOnly)
        assertEquals("2 local only", summary.backupLabel)
    }

    @Test fun waitingCountExcludesPrivateClipsAndMissingFiles() {
        val privateClip = clip(UploadStatus.PRIVATE_LOCAL)
        val deleted = privateClip.copy(localAvailable = false)
        val summary = RecordingSummary.of(listOf(clip(UploadStatus.PENDING), privateClip, deleted))
        assertEquals(1, summary.localOnly)
        assertEquals("1 to save", summary.backupLabel)
        assertEquals("All saved", RecordingSummary.of(listOf(deleted, clip(UploadStatus.UPLOADED))).backupLabel)
    }
}

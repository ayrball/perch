package com.perch.cam.ui

import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ClipSummaryTest {
    private fun clip(status: UploadStatus) = RecordingItem(
        filePath = "/recordings/clip.mp4",
        fileName = "clip.mp4",
        durationSeconds = 30,
        fileSizeBytes = 100,
        createdAtTimestamp = 50_000L,
        uploadStatus = status
    )

    @Test fun privateClipsDoNotWaitForBackup() {
        val privateClip = clip(UploadStatus.PRIVATE_LOCAL)
        val summary = ClipSummary.of(listOf(privateClip, privateClip.copy(id = 2), clip(UploadStatus.UPLOADED)))
        assertEquals(0, summary.waiting)
        assertEquals(2, summary.localOnly)
        assertEquals("2 local only", summary.backupLabel)
    }

    @Test fun waitingCountExcludesPrivateClipsAndMissingFiles() {
        val privateClip = clip(UploadStatus.PRIVATE_LOCAL)
        val deleted = privateClip.copy(localAvailable = false)
        val summary = ClipSummary.of(listOf(clip(UploadStatus.PENDING), privateClip, deleted))
        assertEquals(1, summary.localOnly)
        assertEquals("1 to save", summary.backupLabel)
        assertEquals("All saved", ClipSummary.of(listOf(deleted, clip(UploadStatus.UPLOADED))).backupLabel)
    }
}

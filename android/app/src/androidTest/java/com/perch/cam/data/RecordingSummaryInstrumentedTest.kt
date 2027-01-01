package com.perch.cam.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.storage.RetentionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingSummaryInstrumentedTest {
    @Test fun olderStatusChangesUpdateTotalsEvenWhenTheVisibleListDoesNotChange() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val memory = object : SQLiteOpenHelper(context, null, null, PerchMigrations.VERSION) {
            override fun onCreate(db: SQLiteDatabase) = PerchMigrations.CREATE_STATEMENTS.forEach(db::execSQL)
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
        }
        memory.use {
            val dao = NativeRecordingDao(memory)
            val totals = dao.recordingSummary()
            assertEquals(RecordingSummary(null, 0, 0, 0L), totals.first())
            suspend fun add(status: UploadStatus, time: Long, start: Long = 0L) = dao.insertRecording(
                RecordingItem(
                    filePath = "/test/$time.mp4", fileName = "$time.mp4", uploadStatus = status,
                    durationSeconds = 4, fileSizeBytes = 3_000_000_000L,
                    createdAtTimestamp = time, startedAtTimestamp = start,
                    recovered = status == UploadStatus.PRIVATE_LOCAL
                )
            )
            val pending = add(UploadStatus.PENDING, 10L)
            assertEquals(10L, totals.first().lastEnded)
            val privateId = add(UploadStatus.PRIVATE_LOCAL, 20L, start = 90000L)
            val failed = add(UploadStatus.FAILED, 30L)
            // Fill the visible page without running a refresh for every synthetic row.
            memory.writableDatabase.execSQL("""
                WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i < 1000)
                INSERT INTO recordings(filePath, fileName, durationSeconds, fileSizeBytes,
                    createdAtTimestamp, uploadStatus, hasMotion, hasFace, driveFileId)
                SELECT '/test/new-' || i, 'new-' || i, 1, 100, 1000+i, 'UPLOADED', 0, 0, 'saved-' || i FROM n
            """.trimIndent())
            dao.updateUploadStatus(pending, UploadStatus.UPLOADING, null)
            val visible = dao.getAllRecordings().first()
            assertEquals(1000, visible.size)
            assertTrue(visible.all { it.uploadStatus == UploadStatus.UPLOADED })
            assertEquals(RecordingSummary(94000L, 1, 2, 9_000_100_000L, uploaded = 1000), totals.first())
            dao.updateUploadStatus(pending, UploadStatus.UPLOADED, "saved")
            assertEquals(RecordingSummary(94000L, 0, 2, 9_000_100_000L, uploaded = 1001), totals.first())
            dao.markLocalDeleted(failed)
            assertEquals(RecordingSummary(94000L, 0, 1, 6_000_100_000L, uploaded = 1001), totals.first())
            dao.markLocalDeleted(privateId)
            assertEquals(RecordingSummary(94000L, 0, 0, 3_000_100_000L, uploaded = 1001), totals.first())
            assertEquals(dao.localBytesUsed(), dao.getTotalStorageUsed().first())
            assertEquals(visible, dao.getAllRecordings().first())

            // A metadata change must reach a list observer even if every aggregate stays equal.
            val initial = totals.first()
            val subscribed = CompletableDeferred<Unit>()
            val next = async {
                dao.getAllRecordings().first { page ->
                    subscribed.complete(Unit)
                    page.first().fileName == "renamed.mp4"
                }
            }
            withTimeout(10000) {
                subscribed.await()
                dao.updateRecording(visible.first().copy(fileName = "renamed.mp4"))
                assertEquals(visible.first().id, next.await().first().id)
            }
            assertEquals(initial, totals.first())

            // Retiring an old Drive copy must not put the clip back in the upload queue.
            RetentionManager.retireDriveCopy(dao, "saved")
            assertEquals(UploadStatus.FAILED, dao.getRecordingById(pending)?.uploadStatus)
            assertEquals(initial.copy(localOnly = 1, uploaded = 1000), totals.first())
            assertEquals(0, dao.countByStatus(UploadStatus.PENDING))

            // Older versions could leave UPLOADED rows without a usable file ID.
            for (badId in listOf(null, "", "bad/id", "a\u0000b", "x".repeat(201))) {
                dao.updateUploadStatus(pending, UploadStatus.UPLOADED, badId)
                assertEquals(initial.copy(localOnly = 1, uploaded = 1000), totals.first())
                assertEquals(1000, totals.first().uploaded)
                assertEquals(1001, dao.countByStatus(UploadStatus.UPLOADED))
            }
            dao.updateUploadStatus(pending, UploadStatus.UPLOADED, "Ab_9-" + "x".repeat(195))
            assertEquals(initial, totals.first())
            assertEquals(1001, totals.first().uploaded)
            dao.markLocalDeleted(pending)
            assertEquals(1001, totals.first().uploaded)
            assertEquals(100_000L, totals.first().bytes)
        }
    }
}

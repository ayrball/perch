package com.perch.cam.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.backup.BackupScheduler
import com.perch.cam.backup.shouldSkipImmediateBackup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImmediateBackupInstrumentedTest {
    @Test fun drainedBatchSkipsExtraChecksButNextClipAndStuckUploadStillRun() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = object : SQLiteOpenHelper(context, null, null, PerchMigrations.VERSION) {
            override fun onCreate(db: SQLiteDatabase) = PerchMigrations.CREATE_STATEMENTS.forEach(db::execSQL)
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
        }
        db.use {
            val dao = NativeRecordingDao(db)
            val immediate = setOf(BackupScheduler.IMMEDIATE_WORK_TAG, "com.perch.cam.backup.DriveUploadWorker")
            suspend fun skip() = shouldSkipImmediateBackup(immediate, 0, dao::countByStatus)
            suspend fun add(i: Int) = dao.insertRecording(
                RecordingItem(filePath = "/test/$i.mp4", fileName = "$i.mp4",
                    durationSeconds = 5, fileSizeBytes = 100, createdAtTimestamp = i.toLong())
            )

            val batch = (1..30).map { add(it) }
            assertFalse(skip())
            batch.forEach { dao.updateUploadStatus(it, UploadStatus.UPLOADED, "drive-$it") }
            repeat(batch.size - 1) { assertTrue(skip()) }
            assertFalse(shouldSkipImmediateBackup(immediate, 1, dao::countByStatus))
            val late = add(31)
            assertFalse(skip())
            dao.updateUploadStatus(late, UploadStatus.UPLOADING, null)
            assertEquals(0, dao.countByStatus(UploadStatus.PENDING))
            assertFalse(skip())
            dao.resetStuckUploads()
            assertEquals(UploadStatus.PENDING, dao.getAllRecordings().first().single { it.id == late }.uploadStatus)
            assertFalse(skip())
            dao.updateUploadStatus(late, UploadStatus.UPLOADED, "saved")
            dao.resetStuckUploads()
            assertTrue(skip())
            assertEquals("saved", dao.getRecordingById(late)?.driveFileId)
        }
    }
}

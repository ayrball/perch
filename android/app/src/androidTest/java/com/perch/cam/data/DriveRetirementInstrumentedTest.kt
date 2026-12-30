package com.perch.cam.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.backup.DriveClip
import com.perch.cam.backup.retireThenDelete
import com.perch.cam.storage.RetentionManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DriveRetirementInstrumentedTest {
    private fun database() = object : SQLiteOpenHelper(
        InstrumentationRegistry.getInstrumentation().targetContext, null, null, PerchMigrations.VERSION
    ) {
        override fun onCreate(db: SQLiteDatabase) = PerchMigrations.CREATE_STATEMENTS.forEach(db::execSQL)
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
    }

    private fun clip(name: String) = RecordingItem(
        fileName = name, filePath = "/synthetic/$name", durationSeconds = 7,
        fileSizeBytes = 100, createdAtTimestamp = 10000L,
        uploadStatus = UploadStatus.UPLOADED, driveFileId = "Saved_1"
    )

    @Test fun retiresOnlyExactUploadedMatchesAndRefreshesSummary() = runBlocking {
        database().use { memory ->
            val dao = NativeRecordingDao(memory)
            val local = dao.insertRecording(clip("local"))
            val remote = dao.insertRecording(clip("remote").copy(localAvailable = false))
            val untouched = listOf(
                clip("case").copy(driveFileId = "saved_1"),
                clip("underscore").copy(driveFileId = "SavedX1"),
                clip("busy").copy(uploadStatus = UploadStatus.UPLOADING),
                clip("pending").copy(uploadStatus = UploadStatus.PENDING),
                clip("private").copy(uploadStatus = UploadStatus.PRIVATE_LOCAL)
            ).map { it.copy(id = dao.insertRecording(it)) }
            val before = dao.recordingSummary().first()
            repeat(2) { RetentionManager.retireDriveCopy(dao, "Saved_1") }
            assertEquals(before.copy(uploaded = before.uploaded - 2, localOnly = before.localOnly + 1),
                dao.recordingSummary().first())
            for (id in listOf(local, remote)) {
                val expected = clip(if (id == local) "local" else "remote").copy(
                    id = id, localAvailable = id == local, uploadStatus = UploadStatus.FAILED, driveFileId = null
                )
                assertEquals(expected, dao.getRecordingById(id))
            }
            untouched.forEach { assertEquals(it, dao.getRecordingById(it.id)) }
        }
    }

    @Test fun rejectionOnSecondMatchRollsBackTheEntireStatementAndPropagates() = runBlocking {
        database().use { memory ->
            val dao = NativeRecordingDao(memory)
            val originals = listOf(clip("a"), clip("b")).map { it.copy(id = dao.insertRecording(it)) }
            val db = memory.writableDatabase
            db.execSQL("CREATE TABLE touched (id INTEGER)")
            db.execSQL("""
                CREATE TRIGGER reject_second BEFORE UPDATE ON recordings
                BEGIN
                    SELECT RAISE(ABORT, 'synthetic rejection') WHERE EXISTS (SELECT 1 FROM touched);
                    INSERT INTO touched VALUES (OLD.id);
                END
            """.trimIndent())
            var deleteRequests = 0
            val error = runCatching {
                retireThenDelete(
                    listOf(DriveClip("Saved_1", 100L, 10000L)),
                    current = { true },
                    retire = { RetentionManager.retireDriveCopy(dao, it) },
                    delete = { deleteRequests++; true }
                )
            }.exceptionOrNull()
            assertTrue(error is SQLiteException)
            assertEquals(0, deleteRequests)
            originals.forEach { assertEquals(it, dao.getRecordingById(it.id)) }
            assertEquals(2, dao.recordingSummary().first().uploaded)
            db.rawQuery("SELECT COUNT(*) FROM touched", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        }
    }
}

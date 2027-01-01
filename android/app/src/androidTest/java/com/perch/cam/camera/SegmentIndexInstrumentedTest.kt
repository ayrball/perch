package com.perch.cam.camera

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.perch.cam.data.PerchMigrations
import com.perch.cam.data.NativeRecordingDao
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SegmentIndexInstrumentedTest {
    @Test fun retryAfterIgnoredInsertAndLostAcknowledgementKeepsOneRow() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val memory = object : SQLiteOpenHelper(context, null, null, PerchMigrations.VERSION) {
            override fun onCreate(db: SQLiteDatabase) = PerchMigrations.CREATE_STATEMENTS.forEach(db::execSQL)
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
        }
        memory.use {
            val db = memory.writableDatabase
            val dao = NativeRecordingDao(memory)
            val path = "/recordings/test.mp4"
            val row = ContentValues().apply {
                put("filePath", path)
                put("fileName", "test.mp4")
                put("durationSeconds", 18)
                put("fileSizeBytes", 321)
                put("createdAtTimestamp", 1234)
                put("uploadStatus", "PENDING")
                put("hasMotion", 1)
                put("hasFace", 0)
            }
            db.execSQL("CREATE TRIGGER skip BEFORE INSERT ON recordings BEGIN SELECT RAISE(IGNORE); END")
            var attempts = 0
            val waits = mutableListOf<Long>()
            val indexed = indexSegment(
                insert = {
                    attempts++
                    val id = db.insertWithOnConflict("recordings", null, row, SQLiteDatabase.CONFLICT_REPLACE)
                    if (id > 0) error("Lost acknowledgement after commit")
                    id
                },
                known = { dao.confirmRecordingPath(path) },
                delay = {
                    waits.add(it)
                    db.execSQL("DROP TRIGGER skip")
                }
            )
            assertTrue(indexed)
            assertEquals(path, dao.getAllRecordings().first().single().filePath)
            assertEquals(321L, dao.getTotalStorageUsed().first())
            assertTrue(!dao.confirmRecordingPath("/recordings/%.mp4"))
            assertEquals(2, attempts)
            assertEquals(listOf(1000L), waits)
            db.rawQuery("SELECT durationSeconds, hasMotion FROM recordings", null).use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals(18, it.getInt(0))
                assertEquals(1, it.getInt(1))
            }
            // In this disposable database, hide a display column to force a refresh failure.
            db.execSQL("ALTER TABLE recordings RENAME TO raw_rows")
            db.execSQL("CREATE VIEW recordings AS SELECT id, filePath, createdAtTimestamp FROM raw_rows")
            assertTrue(dao.confirmRecordingPath(path))
        }
    }
}

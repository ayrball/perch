package com.perch.cam.detection

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.PerchMigrations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SnapshotStorageInstrumentedTest {
    @Test fun interruptedWriteLeavesOnlyTextAndNoPrivateDiagnostics() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val marker = UUID.randomUUID().toString()
        val dir = File(context.cacheDir, "test-snapshots-$marker")
        check(dir.mkdir())
        try {
            val logs = com.perch.cam.DiagnosticWindow()
            val snapshots = SnapshotStore(dir) { output, bytes ->
                output.write(bytes, 0, 1)
                throw java.io.IOException(marker)
            }
            val event = AlertEvent(type = AlertType.MOTION, title = "test", description = marker)
            val saved = mutableListOf<AlertEvent>()
            val saver = AlertManager.AlertSaver({ 1L }) { saved.add(it) }
            saver.save(event, snapshots, byteArrayOf(1, 2))
            assertEquals(listOf(event.copy(id = 1)), saved)
            assertTrue(requireNotNull(dir.list()).isEmpty())
            logs.assertPrivate("Could not save snapshot", marker)
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }

    @Test fun matchingTimestampAndTypeKeepSeparatePicturesInSQLite() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "test-snapshots-${UUID.randomUUID()}")
        check(dir.mkdir())
        try {
            val old = File(dir, "alert_123456_motion.jpg").apply { writeText("legacy") }
            SQLiteDatabase.create(null).use { db ->
                PerchMigrations.CREATE_STATEMENTS.forEach(db::execSQL)
                fun insert(event: AlertEvent): Long {
                    val values = ContentValues().apply {
                        put("type", event.type.name)
                        put("title", event.title)
                        put("description", event.description)
                        put("timestamp", event.timestamp)
                        put("faceCount", event.faceCount)
                        put("confidence", event.confidence)
                        put("snapshotPath", event.snapshotPath)
                    }
                    return db.insertOrThrow("alert_events", null, values)
                }
                val base = AlertEvent(type = AlertType.MOTION, timestamp = 123456, title = "test", description = "")
                val pictures = (1..12).associate { it.toString() to ByteArray(8192) { _ -> it.toByte() } }
                val saver = AlertManager.AlertSaver({ insert(it) }, null)
                val snapshots = SnapshotStore(dir)
                coroutineScope {
                    pictures.forEach { (title, bytes) ->
                        launch(Dispatchers.IO) { saver.save(base.copy(title = title), snapshots, bytes) }
                    }
                }
                val paths = mutableSetOf<String>()
                db.rawQuery("SELECT title, snapshotPath FROM alert_events", null).use { rows ->
                    assertEquals(pictures.size, rows.count)
                    while (rows.moveToNext()) {
                        val file = File(rows.getString(1))
                        assertEquals(dir.canonicalFile, file.canonicalFile.parentFile)
                        assertTrue(paths.add(file.name))
                        assertArrayEquals(pictures.getValue(rows.getString(0)), file.readBytes())
                    }
                }
                assertEquals("legacy", old.readText())
            }
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }
}

package com.perch.cam.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingPageInstrumentedTest {
    @Test
    fun filtersBeforeLimitingAndPagesByExclusiveId() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // A null name keeps SQLite in memory and leaves the phone's recordings untouched.
        val helper = object : SQLiteOpenHelper(context, null, null, PerchMigrations.VERSION) {
            override fun onCreate(db: SQLiteDatabase) = PerchMigrations.CREATE_STATEMENTS.forEach(db::execSQL)
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
        }
        helper.use {
            val dao = NativeRecordingDao(helper)
            suspend fun add(
                time: Long, local: Boolean, drive: String? = null,
                status: UploadStatus = UploadStatus.PENDING, recovered: Boolean = false
            ) = dao.insertRecording(
                RecordingItem(
                    filePath = "/private/$time.mp4", fileName = "$time.mp4",
                    durationSeconds = 2, fileSizeBytes = 42, createdAtTimestamp = time,
                    localAvailable = local, driveFileId = drive, uploadStatus = status, recovered = recovered
                )
            )
            val oldest = add(9000, true)
            val remote = add(8000, false, "Ab_9-" + "x".repeat(195))
            add(7000, false)
            add(6000, false, "")
            add(5000, false, "bad/id")
            add(4000, false, "x".repeat(201))
            add(3000, false, "a\u0000b")
            val newest = add(2000, true, "invalid id")

            val first = dao.availableRecordings(null, 2)
            assertEquals(listOf(newest, remote), first.map { it.id })
            val ordinary = add(1000, true)
            val next = dao.availableRecordings(first.last().id, 2)
            assertEquals(listOf(oldest), next.map { it.id })
            assertEquals(7000L, next.single().startedAt)
            assertTrue(dao.availableRecordings(oldest, 2).isEmpty())

            // Invalid private rows must not consume either the page or its lookahead row.
            val status = UploadStatus.PRIVATE_LOCAL
            add(10000, true, "backup", status, recovered = true)
            add(11000, false, "remote", status, recovered = true)
            val valid = add(12000, true, status = status, recovered = true)
            add(13000, true, status = status, recovered = false)
            add(14000, true, "invalid id", status, recovered = true)

            assertEquals(listOf(valid, ordinary), dao.availableRecordings(null, 2).map { it.id })
            assertEquals(listOf(ordinary, newest), dao.availableRecordings(valid, 2).map { it.id })
        }
    }
}

package com.perch.cam.detection

import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SnapshotStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val event = AlertEvent(type = AlertType.MOTION, title = "Motion", description = "", timestamp = 42)
    private val jpeg = byteArrayOf(1, 2, 3)

    @Test fun identicalEventsPublishDistinctCompleteFilesBeforeInsert() = runBlocking {
        val store = SnapshotStore(folder.root)
        val legacy = folder.newFile("alert_42_motion.jpg").apply { writeText("existing") }
        val files = mutableListOf<File>()
        val images = listOf(jpeg, byteArrayOf(4, 5))
        val saver = AlertManager.AlertSaver({
            val file = File(requireNotNull(it.snapshotPath))
            assertEquals(folder.root.canonicalFile, file.canonicalFile.parentFile)
            assertEquals("jpg", file.extension)
            assertArrayEquals(images[files.size], file.readBytes())
            files.add(file)
            files.size.toLong()
        }, null)
        images.forEach { saver.save(event, store, it) }
        assertNotEquals(files[0], files[1])
        files.forEachIndexed { index, file -> assertArrayEquals(images[index], file.readBytes()) }
        assertEquals("existing", legacy.readText())
    }

    @Test fun partialWriteRemovesOnlyNewFileAndStillInsertsAlert() = runBlocking {
        val existing = folder.newFile()
        val store = SnapshotStore(folder.root) { stream, bytes ->
            stream.write(bytes[0].toInt())
            throw IOException()
        }
        val inserted = mutableListOf<AlertEvent>()
        val saver = AlertManager.AlertSaver({ inserted.add(it); 1L }, null)
        saver.save(event.copy(snapshotPath = existing.absolutePath), store, jpeg)
        assertNull(inserted.single().snapshotPath)
        assertEquals(listOf(existing), folder.root.listFiles()!!.toList())
    }

    @Test fun directoryFailureStillInsertsTextAlert() = runBlocking {
        val inserted = mutableListOf<AlertEvent>()
        val saver = AlertManager.AlertSaver({ inserted.add(it); 1L }, null)
        saver.save(event, SnapshotStore { throw IOException() }, jpeg)
        saver.save(event, SnapshotStore { null }, jpeg)
        assertEquals(listOf(event, event), inserted)
    }

    @Test fun partialWriteCancellationDeletesOnlyNewFileAndPropagates() = runBlocking {
        val existing = folder.newFile()
        val cancellation = CancellationException("cancelled")
        val store = SnapshotStore(folder.root) { stream, bytes ->
            stream.write(bytes[0].toInt())
            throw cancellation
        }
        val saver = AlertManager.AlertSaver({ throw AssertionError("Unexpected insert") }, null)
        val caught = runCatching { saver.save(event, store, jpeg) }.exceptionOrNull()
        assertSame(cancellation, caught)
        assertEquals(listOf(existing), folder.root.listFiles()!!.toList())
    }

    @Test fun rejectedInsertsNeverDeleteCallerPaths() = runBlocking {
        val existing = folder.newFile()
        val supplied = event.copy(snapshotPath = existing.absolutePath)
        for (id in listOf(0L, -1L)) {
            val saver = AlertManager.AlertSaver({ id }) { throw AssertionError("Unexpected announcement") }
            saver.save(supplied)
            saver.save(supplied, SnapshotStore(folder.root), jpeg)
            assertEquals(listOf(existing), folder.root.listFiles()!!.toList())
        }
    }

    @Test fun cancellationWaitingForInsertRemovesOnlyWaitingFile() = runBlocking {
        val store = SnapshotStore(folder.root)
        val release = CompletableDeferred<Unit>()
        val saver = AlertManager.AlertSaver({ release.await(); 1L }, null)
        val first = launch(start = CoroutineStart.UNDISPATCHED) { saver.save(event, store, jpeg) }
        val saved = folder.root.listFiles()!!.single()
        try {
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { saver.save(event, store, jpeg) }
            assertEquals(2, folder.root.listFiles()!!.size)
            waiting.cancelAndJoin()
            assertEquals(listOf(saved), folder.root.listFiles()!!.toList())
        } finally {
            release.complete(Unit)
        }
        first.join()
        assertTrue(saved.exists())
    }

    @Test fun uncertainInsertAndFailedAnnouncementKeepSnapshots() = runBlocking {
        val store = SnapshotStore(folder.root)
        for (duringInsert in listOf(true, false)) {
            for (failure in listOf(IOException(), CancellationException("cancelled"))) {
                var path: String? = null
                var announced = false
                val saver = AlertManager.AlertSaver({
                    path = it.snapshotPath
                    if (duringInsert) throw failure
                    1L
                }) {
                    announced = true
                    assertEquals(path, it.snapshotPath)
                    throw failure
                }
                val caught = runCatching { saver.save(event, store, jpeg) }.exceptionOrNull()
                if (failure is CancellationException) assertSame(failure, caught) else assertNull(caught)
                assertEquals(!duringInsert, announced)
                assertArrayEquals(jpeg, File(requireNotNull(path)).readBytes())
            }
        }
    }
}

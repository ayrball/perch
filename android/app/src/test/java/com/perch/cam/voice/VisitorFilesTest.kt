package com.perch.cam.voice

import com.perch.cam.data.AlertType
import com.perch.cam.detection.AlertManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

class VisitorFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val dir get() = temp.root.canonicalFile
    private val old get() = File(dir, "message_42.m4a")
    private val id = UUID.fromString("918222ab-2063-45c6-9da6-48b8fa725986")

    @Test fun repeatedTimeAndUuidCollisionLeaveBothRecordingsAndLegacyAudioIntact() {
        old.writeText("old")
        val first = checkNotNull(VisitorFiles.reserve(dir) { id }).file
        first.writeText("first")
        assertNull(VisitorFiles.reserve(dir) { id })
        var calls = 0
        val second = checkNotNull(VisitorFiles.reserve(dir) { if (calls++ == 0) id else UUID.randomUUID() }).file
        second.writeText("second")
        assertEquals(2, calls)
        assertEquals(4, UUID.fromString(second.name.removePrefix("visitor_").removeSuffix(".m4a")).version())
        assertEquals("old", VisitorFiles.resolve(dir, 42, null)?.readText())
        assertEquals("first", VisitorFiles.resolve(dir, 42, first.name)?.readText())
        assertEquals("second", VisitorFiles.resolve(dir, 42, second.name)?.readText())
        assertEquals(second, VisitorFiles.resolve(dir, 1, second.name))
    }

    @Test fun invalidOrMissingNameNeverSelectsLegacyAudio() {
        old.writeText("old")
        val name = "visitor_$id.m4a"
        assertNull(VisitorFiles.resolve(dir, 42, name))
        File(dir, name).writeText("valid")
        for (bad in listOf("", old.name, "../$name", "./$name", "..\\$name", File(dir, name).path,
            name.uppercase(), name.replace("-45c6", "-15c6"), name.replace("-9da6", "-7da6"),
            "$name.bak", "$name\n", "$name\u0000")) {
            assertNull(bad, VisitorFiles.resolve(dir, 42, bad))
        }
        val folder = File(dir, "visitor_${UUID.randomUUID()}.m4a")
        assertTrue(folder.mkdir())
        assertNull(VisitorFiles.resolve(dir, 42, folder.name))
        assertNull(VisitorFiles.reserve(old))
    }

    @Test fun symlinksCannotRedirectReservationOrPlayback() {
        val outside = temp.newFolder().canonicalFile
        val audio = File(outside, "message_42.m4a").apply { writeText("private") }
        val alias = File(dir, "alias")
        val named = File(dir, "visitor_$id.m4a")
        try {
            Files.createSymbolicLink(alias.toPath(), outside.toPath())
            Files.createSymbolicLink(old.toPath(), audio.toPath())
            Files.createSymbolicLink(named.toPath(), audio.toPath())
        } catch (e: IOException) {
            assumeNoException(e) // Windows may require permission to create symbolic links.
        } catch (e: UnsupportedOperationException) {
            assumeNoException(e)
        }
        assertNull(VisitorFiles.resolve(dir, 42, null))
        assertNull(VisitorFiles.resolve(dir, 42, named.name))
        assertNull(VisitorFiles.resolve(alias, 42, null))
        assertNull(VisitorFiles.reserve(alias))
        assertEquals(listOf(audio), outside.listFiles()!!.toList())
        assertEquals("private", audio.readText())
    }

    @Test fun discardingADraftCannotDeleteAnotherDraftOrAReplacement() {
        val stale = File(dir, "voice_new.m4a").apply { writeText("old") }
        val draft = checkNotNull(VisitorFiles.reserve(dir))
        val next = checkNotNull(VisitorFiles.reserve(dir))
        draft.file.writeText("draft")
        next.file.writeText("next")
        draft.discard()
        assertFalse(draft.file.exists())
        assertEquals("next", next.readDraft()?.decodeToString())
        assertEquals("old", stale.readText())
        assertTrue(next.file.renameTo(File(dir, "moved")))
        val replacement = File(dir, "other").apply { writeText("replacement") }
        assertTrue(replacement.renameTo(next.file))
        assertNull(next.readDraft())
        next.discard()
        assertEquals("replacement", next.file.readText())
    }

    private class FakeRecorder(
        val starts: Boolean = true,
        val stops: Boolean = true,
        override val loudest: Int = 2000,
        override val seconds: Int = 3
    ) : VisitorRecorder {
        var started = false
        var stopCount = 0
        override fun start(reserved: VisitorFiles.Reserved): Boolean {
            started = true
            assertTrue(reserved.ownsFile())
            reserved.file.writeText("new")
            return starts
        }
        override fun measure() = Unit
        override fun stop(): Boolean {
            stopCount++
            return stops
        }
    }

    @Test fun failuresAndUnusableAudioRemoveOnlyTheNewFile() = runTest {
        old.writeText("old")
        for (fake in listOf(FakeRecorder(starts = false), FakeRecorder(stops = false),
            FakeRecorder(loudest = 1500), FakeRecorder(seconds = 1))) {
            recordVisitor(dir, fake, { true }, { true }) { _, _ -> error("unexpected alert") }
            assertEquals(1, fake.stopCount)
            assertEquals(listOf(old), dir.listFiles()!!.toList())
            assertEquals("old", old.readText())
        }
    }

    @Test fun permissionOrSettingsChangeBeforeStartDuringCaptureOrAtStop() = runTest {
        for (denyAt in 1..3) {
            var checks = 0
            val fake = FakeRecorder()
            recordVisitor(dir, fake, { ++checks != denyAt }, { true }) { _, _ -> error("unexpected alert") }
            assertEquals(denyAt != 1, fake.started)
            assertTrue(dir.listFiles()!!.isEmpty())
        }
    }

    @Test fun cancellationDiscardsEvenLongLoudAudio() = runTest {
        val fake = FakeRecorder()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            recordVisitor(dir, fake, { true }, { false }) { _, _ -> error("unexpected alert") }
        }
        assertTrue(fake.started)
        job.cancelAndJoin()
        assertEquals(1, fake.stopCount)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun onlyConfirmedInsertsNotifyAndOnlyKnownFailuresDiscard() = runTest {
        old.writeText("old")
        for (id in listOf(-1L, 0L, null, 42L)) {
            var announced = false
            var notified = false
            var insertedName: String? = null
            val saver = AlertManager.AlertSaver({ event ->
                assertEquals(AlertType.MESSAGE, event.type)
                assertEquals(42L, event.timestamp)
                insertedName = event.visitorFileName
                id ?: throw IOException("Unknown insert outcome")
            }) { announced = true }
            recordVisitor(dir, FakeRecorder(), { true }, { true }) { seconds, reserved ->
                assertEquals(3, seconds)
                saver.saveVisitor(42, seconds, reserved) { notified = true }
                assertEquals(reserved.file.name, insertedName)
                if (id == null || id > 0) assertEquals("new", reserved.file.readText())
                else assertFalse(reserved.file.exists())
            }
            assertEquals(id == 42L, announced)
            assertEquals(id == 42L, notified)
            assertEquals("old", old.readText())
        }
        assertEquals(3, dir.listFiles()!!.size)
    }

    @Test fun alreadyCancelledCallerDiscardsBeforeInsert() = runTest {
        val reserved = checkNotNull(VisitorFiles.reserve(dir))
        val saver = AlertManager.AlertSaver({ error("unexpected insert") }, null)
        launch(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            saver.saveVisitor(42, 3, reserved) { error("unexpected notification") }
        }.join()
        assertFalse(reserved.file.exists())
    }

    @Test fun cancellationWhileWaitingDiscardsOnlyTheWaitingRecording() = runTest {
        val first = checkNotNull(VisitorFiles.reserve(dir))
        val waiting = checkNotNull(VisitorFiles.reserve(dir))
        val release = CompletableDeferred<Unit>()
        var inserts = 0
        val saver = AlertManager.AlertSaver({ inserts++; release.await(); 1L }, null)
        val saving = launch(start = CoroutineStart.UNDISPATCHED) {
            saver.saveVisitor(42, 3, first) {}
        }
        val queued = launch(start = CoroutineStart.UNDISPATCHED) {
            saver.saveVisitor(42, 3, waiting) { error("unexpected notification") }
        }
        queued.cancelAndJoin()
        release.complete(Unit)
        saving.join()
        assertEquals(1, inserts)
        assertTrue(first.ownsFile())
        assertFalse(waiting.file.exists())
    }

    @Test fun cancellationInsideInsertKeepsAudioWithoutNotifying() = runTest {
        val reserved = checkNotNull(VisitorFiles.reserve(dir))
        val saver = AlertManager.AlertSaver({ awaitCancellation() }, null)
        val saving = launch(start = CoroutineStart.UNDISPATCHED) {
            saver.saveVisitor(42, 3, reserved) { error("unexpected notification") }
        }
        saving.cancelAndJoin()
        assertTrue(reserved.ownsFile())
    }
}

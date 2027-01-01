package com.perch.cam.voice

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VisitorFilesInstrumentedTest {
    @Test fun cacheCleanupRemovesOnlyOldTemporaryVoiceFiles() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "draft-test-${UUID.randomUUID()}")
        check(root.mkdir())
        val cache = VisitorFiles.DraftCache()
        val dir = requireNotNull(cache.prepare(root))
        try {
            val draft = requireNotNull(VisitorFiles.reserve(dir))
            val other = File(dir, "unrelated.m4a").apply { writeText("keep") }
            val permanent = requireNotNull(VisitorFiles.reserve(root))
            assertEquals(dir, cache.prepare(root))
            assertTrue(draft.ownsFile())
            val restarted = VisitorFiles.DraftCache()
            assertEquals(dir, restarted.prepare(root))
            assertFalse(draft.file.exists())
            assertTrue(permanent.ownsFile())
            assertEquals("keep", other.readText())
            permanent.discard()
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
            root.listFiles()?.forEach { it.delete() }
            root.delete()
        }
    }

    @Test fun clockRollbackNeverReplacesOrRedirectsEarlierVisitorAudio() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.filesDir, "test-visitor-${UUID.randomUUID()}")
        check(root.mkdir())
        val context = object : ContextWrapper(base) {
            override fun getFilesDir(): File = root
        }
        val dir = File(root, "visitor_messages")
        try {
            assertTrue(dir.mkdir())
            val old = File(dir, "message_42.m4a").apply { writeText("old") }
            val first = requireNotNull(VisitorFiles.reserve(dir))
            val one = first.file.apply { writeText("first") }
            val two = requireNotNull(VisitorFiles.reserve(dir)).file.apply { writeText("second") }
            fun lookup(name: String?) = Greeter.visitorMessage(context, 42L, name)
            assertEquals("first", lookup(one.name)?.readText())
            assertEquals("second", lookup(two.name)?.readText())
            assertEquals("old", lookup(null)?.readText())
            assertNull(lookup(""))
            assertNull(lookup(old.name))
            assertTrue(two.delete())
            assertNull(lookup(two.name))
            Files.createSymbolicLink(two.toPath(), old.toPath())
            assertNull(lookup(two.name))
            // A nonempty file must be refused before MediaRecorder is created.
            assertFalse(VoiceRecorder(context).start(first))
            assertEquals("first", one.readText())
            assertEquals("old", old.readText())
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
            root.delete()
        }
    }
}

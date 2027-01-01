package com.perch.cam.voice

import com.perch.cam.util.MiniJson
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.CancellationException

class MessageDurabilityTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = folder.root
    private val index get() = dir.resolve("messages.json")
    private val store by lazy { MessageStore(dir) }
    private val audio = ByteArray(128).also { "ftyp".toByteArray().copyInto(it, 4) }

    @Test fun greetingsUseConfiguredOrFirstOnlyForReadableLists() {
        val starters = MessageStore.STARTERS
        assertEquals(starters, store.checkedMessages())
        assertEquals(starters[1], store.greeting(starters[1].id))
        assertEquals(starters.first(), store.greeting("missing"))
        starters.forEach { assertTrue(store.remove(it.id)) }
        assertNull(store.greeting("hello"))
        val first = store.addText("One")!!
        val second = store.addVoice("Two", audio, 2)!!
        assertEquals(second, store.greeting(second.id))
        assertEquals(first, store.greeting("hello"))
        index.writeText("{")
        assertEquals(starters, store.all())
        assertNull(store.greeting("hello"))
        assertThrows(IOException::class.java) { store.checkedMessages() }
    }

    @Test fun directorySyncSeesCommittedIndexAndFailureKeepsAudio() {
        val failure = IOException("Directory sync failed")
        val broken = MessageStore(dir, { "new" }, syncDirectory = { path ->
            assertEquals(dir.toPath(), path)
            assertEquals("new", MessageStore(dir).checkedMessages().last().id)
            throw failure
        })
        assertSame(failure, assertThrows(IOException::class.java) { broken.addVoice("New", audio, 2) })
        val restarted = MessageStore(dir)
        assertArrayEquals(audio, restarted.audio("new")!!.readBytes())
        assertNotNull(restarted.addText("Later"))
        assertArrayEquals(audio, restarted.audio("new")!!.readBytes())
    }

    @Test fun retrySyncsParentEvenWhenFirstSaveAlreadyCreatedTheDirectory() {
        val messages = dir.resolve("messages")
        assertFalse(messages.exists())
        val calls = mutableListOf<java.nio.file.Path>()
        val failure = IOException("Parent sync failed")
        val ids = listOf("first", "second").iterator()
        val saving = MessageStore(messages, { ids.next() }, syncDirectory = { path ->
            calls.add(path)
            if (path == dir.toPath() && calls.size == 2) throw failure
        })
        val order = listOf(messages.toPath(), dir.toPath())
        assertSame(failure, assertThrows(IOException::class.java) { saving.addVoice("First", audio, 2) })
        assertEquals(order, calls)
        assertArrayEquals(audio, MessageStore(messages).audio("first")!!.readBytes())

        val second = saving.addVoice("Second", audio, 3)!!
        assertEquals(order + order, calls)
        val restarted = MessageStore(messages)
        assertArrayEquals(audio, restarted.audio("first")!!.readBytes())
        assertEquals(second, restarted.find("second"))
    }

    @Test fun cancellationAndMoveErrorsRespectTheCommitPoint() {
        for (committed in listOf(false, true)) {
            for (failure in listOf(CancellationException(), IOException("Move failed"))) {
                val broken = MessageStore(dir, { "new" }) { source, target ->
                    if (committed) Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
                    throw failure
                }
                assertSame(failure, assertThrows(Exception::class.java) { broken.addVoice("New", audio, 2) })
                val restarted = MessageStore(dir)
                assertEquals(committed, dir.resolve("new.m4a").exists())
                assertEquals(committed, restarted.checkedMessages().any { it.id == "new" })
                if (committed) {
                    assertArrayEquals(audio, restarted.audio("new")!!.readBytes())
                    assertTrue(restarted.remove("new"))
                }
            }
        }
    }

    // Skip normal exception cleanup to simulate a process stopping at the move.
    private class InterruptedSave : Error()

    @Test fun restartRecoversOnlyThePendingRecordingAfterIndexRepair() {
        val old = store.addVoice("Old", audio, 3)!!
        val legacy = dir.resolve("messages.tmp").apply { writeText("legacy") }
        val unrelated = dir.resolve("other.m4a").apply { writeText("other") }
        val before = index.readBytes()
        val files = dir.list()!!.toSet()
        val broken = MessageStore(dir, { "pending" }) { _, _ -> throw InterruptedSave() }
        repeat(3) {
            assertThrows(InterruptedSave::class.java) { broken.addVoice("New", audio, 2) }
        }
        val pending = dir.resolve("pending.m4a")
        assertArrayEquals(audio, pending.readBytes())
        index.writeText("{")
        val restarted = MessageStore(dir)
        assertThrows(IOException::class.java) { restarted.addText("Blocked") }
        assertArrayEquals(audio, pending.readBytes())
        index.writeBytes(before)
        assertNotNull(restarted.addText("Retry"))
        assertEquals(files, dir.list()!!.toSet())
        assertEquals("legacy", legacy.readText())
        assertEquals("other", unrelated.readText())
        assertArrayEquals(audio, restarted.audio(old.id)!!.readBytes())
    }

    @Test fun restartAfterMoveKeepsAudioAndReleasesWorkFiles() {
        val broken = MessageStore(dir, { "new" }, syncDirectory = { throw InterruptedSave() })
        assertThrows(InterruptedSave::class.java) { broken.addVoice("New", audio, 2) }
        val restarted = MessageStore(dir)
        assertNotNull(restarted.addText("Retry"))
        assertEquals(setOf(index.name, "new.m4a"), dir.list()!!.toSet())
        assertArrayEquals(audio, restarted.audio("new")!!.readBytes())
    }

    @Test fun recoveryNeverDeletesAReplacementAtThePendingPath() {
        val broken = MessageStore(dir, { "new" }) { _, _ -> throw InterruptedSave() }
        assertThrows(InterruptedSave::class.java) { broken.addVoice("New", audio, 2) }
        val replacement = dir.resolve("new.m4a")
        assertTrue(replacement.delete())
        replacement.writeText("unrelated")
        assertNotNull(MessageStore(dir).addText("Retry"))
        assertEquals("unrelated", replacement.readText())
    }

    @Test fun identicalBytesAndTimestampDoNotProveOwnership() {
        val broken = MessageStore(dir, { "new" }) { _, _ -> throw InterruptedSave() }
        assertThrows(InterruptedSave::class.java) { broken.addVoice("New", audio, 2) }
        val target = dir.resolve("new.m4a").toPath()
        val other = dir.resolve("other.m4a").toPath()
        Files.write(other, audio)
        Files.setLastModifiedTime(other, Files.getLastModifiedTime(target))
        Files.move(other, target, REPLACE_EXISTING)
        assertNotNull(MessageStore(dir).addText("Retry"))
        assertArrayEquals(audio, Files.readAllBytes(target))
    }

    @Test fun recoveryKeepsChangedContentsEvenWithTheOriginalFileIdentity() {
        val broken = MessageStore(dir, { "new" }) { _, _ -> throw InterruptedSave() }
        assertThrows(InterruptedSave::class.java) { broken.addVoice("New", audio, 2) }
        val target = dir.resolve("new.m4a").toPath()
        val time = Files.getLastModifiedTime(target)
        val changed = audio.copyOf().also { it[0] = 1 }
        Files.write(target, changed)
        Files.setLastModifiedTime(target, time)
        assertNotNull(MessageStore(dir).addText("Retry"))
        assertArrayEquals(changed, Files.readAllBytes(target))
    }

    @Test fun restartWithDamagedStageKeepsUnverifiedAudioAndAllowsSaving() {
        val original = store.addText("Original")!!
        val broken = MessageStore(dir, { "pending" }) { _, _ -> throw InterruptedSave() }
        assertThrows(InterruptedSave::class.java) { broken.addVoice("Pending", audio, 2) }
        val work = dir.resolve(".perch-message-save-v1")
        work.resolve("index").writeText("{")

        val added = MessageStore(dir).addText("Retry")!!
        assertEquals(MessageStore.STARTERS + original + added, MessageStore(dir).checkedMessages())
        assertArrayEquals(audio, dir.resolve("pending.m4a").readBytes())
        assertFalse(work.exists())
    }

    @Test fun damagedRecoveryProofCannotAuthorizeDeletion() {
        val broken = MessageStore(dir, { "new" }) { _, _ -> throw InterruptedSave() }
        assertThrows(InterruptedSave::class.java) { broken.addVoice("New", audio, 2) }
        dir.resolve(".perch-message-save-v1/recording-id").writeBytes(ByteArray(32))
        assertNotNull(MessageStore(dir).addText("Retry"))
        assertArrayEquals(audio, dir.resolve("new.m4a").readBytes())
    }

    @Test fun unclaimedWorkFolderDoesNotAuthorizeCleanup() {
        val unknown = folder.newFolder(".perch-message-save-v1").resolve("audio")
        unknown.writeText("unrelated")
        assertThrows(IOException::class.java) { store.addText("Next") }
        assertEquals("unrelated", unknown.readText())
        assertFalse(index.exists())
    }

    @Test fun unrelatedNextFileSurvivesSuccessfulSaves() {
        val unknown = dir.resolve(".perch-messages-v1.next").apply { writeText("other") }
        val voice = store.addVoice("New", audio, 2)!!
        val text = store.addText("Next")!!
        assertEquals(MessageStore.STARTERS + voice + text, MessageStore(dir).checkedMessages())
        assertArrayEquals(audio, store.audio(voice.id)!!.readBytes())
        assertEquals("other", unknown.readText())
        assertEquals(setOf(unknown.name, index.name, "${voice.id}.m4a"), dir.list()!!.toSet())
    }

    @Test fun failedReplacementPreservesOldFilesAndAllowsRetry() {
        val old = store.addVoice("Old", audio, 3)!!
        val before = index.readBytes()
        val files = dir.list()!!.toSet()
        val failure = IOException("Injected move failure")
        val broken = MessageStore(dir, { "new" }) { source, target ->
            assertEquals(index.toPath(), target)
            assertEquals(target.parent.resolve(".perch-message-save-v1/index"), source)
            assertTrue(source.toFile().length() > 0)
            throw failure
        }
        assertSame(failure, assertThrows(IOException::class.java) { broken.addText("Next") })
        assertSame(failure, assertThrows(IOException::class.java) { broken.addVoice("New", audio, 4) })
        assertSame(failure, assertThrows(IOException::class.java) { broken.remove(old.id) })
        assertEquals(files, dir.list()!!.toSet())
        assertArrayEquals(before, index.readBytes())
        val restarted = MessageStore(dir)
        assertEquals(old, restarted.find(old.id))
        assertArrayEquals(audio, restarted.audio(old.id)!!.readBytes())
        val next = restarted.addVoice("Next", audio, 5)!!
        assertTrue(restarted.remove(old.id))
        assertEquals(MessageStore.STARTERS + next, MessageStore(dir).all())
    }

    @Test fun existingAudioIsNeverOverwrittenOrRemovedOnCollision() {
        val existing = dir.resolve("taken.m4a").apply { writeText("original") }
        val collision = MessageStore(dir, { "taken" }) { _, _ -> fail("Unexpected replacement") }
        assertThrows(IOException::class.java) { collision.addVoice("Next", audio, 2) }
        assertEquals("original", existing.readText())
        assertFalse(index.exists())
    }

    private fun refuseChanges() {
        assertEquals(MessageStore.STARTERS, store.all())
        assertThrows(IOException::class.java) { store.addText("Next") }
        assertThrows(IOException::class.java) { store.addVoice("New", audio, 3) }
        assertThrows(IOException::class.java) { store.remove("hello") }
        assertEquals(setOf(index.name), dir.list()!!.toSet())
    }

    @Test fun unreadableIndexIsNotFirstUse() {
        assertTrue(index.mkdir())
        refuseChanges()
        assertTrue(index.isDirectory)
    }

    @Test fun damagedRowsBlockTheWholeMutationUntilRepair() {
        val good = """{"id":"hello","name":"Old","text":"Hello"}"""
        val voice = """{"id":"v","name":"Voice","text":null,"seconds":3}"""
        for (bad in listOf(
            good, "null", "{}", voice.replace("v\"", "../\""), voice.replace("Voice", " "),
            voice.replace("null", "false"), voice.replace("\"text\":null,", ""),
            voice.replace("3", "null"), voice.replace("3", "3.5"), voice.replace("3", "31"),
            voice.replace("3", "-1"), voice.replace("3", "4294967296"), voice.replace("3", "\"3\""),
            voice.replace("null", "\"Text\""), voice.replace("3", "03"), voice.replace("3", "+3"),
            voice.replace("Voice", "\\uD800"), voice.replace("Voice", "\\u+041"),
            voice.replace("Voice", "A\nB"), voice.replace("Voice", "X\",\"name\":\"Y")
        )) {
            val damaged = """{"messages":[$good,$bad]}"""
            index.writeText(damaged)
            refuseChanges()
            assertEquals(damaged, index.readText())
        }
        index.writeText("""{"messages":[$good,$voice]}""")
        val expected = listOf(SavedMessage("hello", "Old", "Hello"), SavedMessage("v", "Voice", null, 3))
        val added = store.addText("Next")!!
        assertEquals(expected + added, MessageStore(dir).all())
    }

    @Test fun invalidBytesOrOversizeCannotBecomeAnEmptyList() {
        val corrupt = """{"messages":[{"id":"a","name":"X","text":"Hi"}]}""".toByteArray()
        corrupt[corrupt.indexOf('X'.code.toByte())] = 0xff.toByte()
        val empty = """{"messages":[]}"""
        for (bytes in listOf(
            corrupt, (empty + " ".repeat(128 * 1024)).toByteArray(),
            (empty + "\u2003").toByteArray(), """{"messages":[],"messages":[]}""".toByteArray(),
            "{".toByteArray()
        )) {
            index.writeBytes(bytes)
            refuseChanges()
            assertArrayEquals(bytes, index.readBytes())
        }
    }

    @Test fun strictParsingIsOptIn() {
        for (json in listOf(
            """{"a":null,"\u0061":1}""", """{"a":"\u+041"}""", "{\"a\":\"\t\"}",
            """{"a":01}""", """{"a":+1}""", """{"a":1.}""", "\u2003{}"
        )) {
            assertNotNull(MiniJson.parseObject(json))
            assertNull(MiniJson.parseObjectStrict(json))
        }
        assertNotNull(MiniJson.parseObjectStrict("""{"a":-2.5e+2,"b":"\uD83D\uDE00\n"}"""))
    }

    @Test fun metadataSurvivesUnicodeAtTheLabelBoundary() {
        val prefix = "a".repeat(59)
        val raw = prefix + "😀 end"
        val text = store.addText(raw)!!
        val voice = store.addVoice(raw, audio, 42)!!
        assertEquals(SavedMessage(text.id, prefix, raw), text)
        assertEquals(SavedMessage(voice.id, prefix, null, 30), voice)
        val before = index.readBytes()
        assertThrows(IOException::class.java) { store.addText("bad\uD800") }
        assertArrayEquals(before, index.readBytes())
        assertEquals(MessageStore.STARTERS + text + voice, MessageStore(dir).all())
    }
}

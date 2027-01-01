package com.perch.cam.voice

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.ui.SettingsMessages
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class MessageStorageInstrumentedTest {
    private class InterruptedSave : Error()

    @get:Rule val folder = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test fun interruptedVoicePublicationRecoversWithoutTouchingOtherRecordings() {
        val directory = folder.newFolder("interruption")
        val audio = ByteArray(128).also { "ftyp".toByteArray().copyInto(it, 4) }
        val old = MessageStore(directory).addVoice("Existing", audio, 2)!!
        val interrupt = MessageStore(directory, { "pending" }) { _, _ -> throw InterruptedSave() }
        val failure = runCatching { interrupt.addVoice("Interrupted", audio, 2) }.exceptionOrNull()
        assertTrue(failure is InterruptedSave)
        val pending = directory.resolve("pending.m4a")
        assertTrue(pending.exists())
        val reopened = MessageStore(directory)
        assertNull(reopened.find("pending"))
        val text = reopened.addText("Retry")!!
        assertFalse(pending.exists())
        assertArrayEquals(audio, reopened.audio(old.id)!!.readBytes())
        assertEquals(text, MessageStore(directory).find(text.id))
    }

    @Test fun cameraSettingsDistinguishFirstUseFromDamagedStorage() = runBlocking {
        val directory = folder.newFolder("settings")
        val store = MessageStore(directory)
        val choices = SettingsMessages { store.checkedMessages() }
        choices.refresh()
        assertEquals(MessageStore.STARTERS, choices.rows)
        val custom = store.addText("Custom test greeting")!!
        val index = directory.resolve("messages.json")
        val saved = index.readBytes()
        index.writeText("{")
        choices.refresh()
        assertTrue(choices.failed)
        assertNull(choices.rows)
        assertFalse(choices.canToggleGreeting(false))
        assertTrue(choices.canToggleGreeting(true))
        assertEquals("{", index.readText())
        index.writeBytes(saved)
        choices.refresh()
        assertFalse(choices.failed)
        assertEquals(custom, choices.rows!!.last())
    }

    @Test fun voiceSurvivesRejectedChangeAndNextSuccessfulReplacement() {
        val directory = folder.root.resolve("messages")
        assertFalse(directory.exists())
        val store = MessageStore(directory)
        val audio = ByteArray(512).also { "ftyp".toByteArray().copyInto(it, 4) }
        val voice = store.addVoice("Front door", audio, 3)!!
        val file = store.audio(voice.id)!!
        val index = directory.resolve("messages.json")
        val good = index.readBytes()
        val damaged = good.copyOf(good.size / 2)
        index.writeBytes(damaged)
        val failure = runCatching { store.remove(voice.id) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertArrayEquals(damaged, index.readBytes())
        assertArrayEquals(audio, file.readBytes())

        index.writeBytes(good)
        // A reader already holding the old file must keep seeing the complete old list.
        val text = index.inputStream().use { before ->
            val added = store.addText("Good morning")!!
            assertArrayEquals(good, before.readBytes())
            added
        }
        val reopened = MessageStore(directory)
        assertEquals(text, reopened.find(text.id))
        assertArrayEquals(audio, reopened.audio(voice.id)!!.readBytes())
        assertTrue(reopened.remove(voice.id))
        assertNull(MessageStore(directory).find(voice.id))
        assertFalse(file.exists())
    }
}

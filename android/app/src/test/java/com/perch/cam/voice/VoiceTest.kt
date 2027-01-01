package com.perch.cam.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LingerPolicyTest {
    private val p = LingerPolicy()
    /** The seconds at which it greets, looking twice a second. */
    private fun greets(range: IntRange, people: (Int) -> Int) =
        range.flatMap { s -> listOf(s * 1000L, s * 1000L + 500).filter { p.update(it, people(s), 15) }.map { s } }

    @Test
    fun quietHoursResetTheWaitAndBusySpeechDoesNotConsumeTheGreeting() {
        assertFalse(p.update(0, 1, 5))
        assertFalse(p.update(4_000, 1, 5, allowed = false))
        assertFalse(p.update(5_000, 1, 5))
        assertFalse(p.update(9_999, 1, 5))
        assertFalse(p.update(10_000, 1, 5, busy = true))
        assertTrue(p.update(10_500, 1, 5))
        assertFalse(p.update(11_000, 1, 5))
    }

    @Test
    fun itGreetsOnceAfterTheDelay() = assertEquals(listOf(15), greets(0..300) { 1 })

    @Test
    fun somebodyWhoOnlyWalksPastIsNotGreeted() = assertEquals(emptyList<Int>(), greets(0..100) { if (it < 10) 1 else 0 })

    @Test
    fun turningAwayForAMomentDoesNotStartTheClockAgain() = assertEquals(listOf(15), greets(0..60) { if (it in 6..10) 0 else 1 })

    @Test
    fun theNextVisitorIsGreetedAgain() = assertEquals(listOf(15, 115), greets(0..200) { if (it in 30..99) 0 else 1 })
}

class MessageStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir by lazy { File(folder.root, "messages") }
    private val store by lazy { MessageStore(dir) }
    private val audio = ByteArray(500).also { "ftyp".toByteArray().copyInto(it, 4) }

    @Test
    fun startsWithMessagesThatCanBeDeleted() {
        assertEquals(MessageStore.STARTERS, store.all())
        MessageStore.STARTERS.forEach { assertTrue(store.remove(it.id)) }
        assertTrue("they do not come back", MessageStore(dir).all().isEmpty())
    }

    @Test
    fun textAndVoiceSurviveARestart() {
        val text = store.addText("  Line one\nline two ")!!
        val voice = store.addVoice("Come in", audio, 4)!!
        val again = MessageStore(dir)
        assertEquals("Line one line two", again.find(text.id)!!.text)
        assertEquals(voice, again.find(voice.id))
        assertEquals(500L, again.audio(voice.id)!!.length())
        assertNull(again.audio(text.id))
        assertTrue(again.remove(voice.id))
        assertFalse(File(dir, "${voice.id}.m4a").exists())
    }

    @Test
    fun refusesWhatIsNotAMessage() {
        assertNull(store.addText(" \n "))
        assertNull(store.addText("x".repeat(MessageStore.MAX_TEXT + 1)))
        assertNull(store.addVoice("x", ByteArray(500), 4))
        assertNull(store.addVoice("x", ByteArray(MessageStore.MAX_AUDIO_BYTES + 1).also { "ftyp".toByteArray().copyInto(it, 4) }, 4))
        assertFalse(store.remove("nope"))
    }

    @Test
    fun theListHasAnEnd() {
        repeat(MessageStore.MAX_MESSAGES - store.all().size) { assertNotNull(store.addText("message $it")) }
        assertNull(store.addText("one too many"))
        assertNull(store.addVoice("one too many", audio, 4))
    }

    @Test
    fun aDamagedListFallsBackInsteadOfCrashing() {
        dir.mkdirs()
        File(dir, "messages.json").writeText("{ half")
        assertEquals(MessageStore.STARTERS, store.all())
    }
}

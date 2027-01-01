package com.perch.cam.ui

import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SettingsMessagesTest {
    @Test fun failedRefreshDropsChoicesUntilRetry() = runBlocking {
        val first = SavedMessage("1", "Hello", "Hello")
        val next = SavedMessage("2", "Welcome", "Welcome")
        var attempts = 0
        val messages = SettingsMessages {
            when (++attempts) {
                1 -> listOf(first)
                2 -> throw IOException("private details")
                else -> listOf(next)
            }
        }
        assertFalse(messages.canToggleGreeting(false))
        messages.refresh()
        assertEquals(listOf(first), messages.rows)
        messages.refresh()
        assertEquals(2, attempts)
        assertTrue(messages.failed)
        assertNull(messages.rows)
        assertTrue(messages.canToggleGreeting(true))
        assertFalse(messages.canToggleGreeting(false))

        messages.refresh()
        assertFalse(messages.failed)
        assertEquals(listOf(next), messages.rows)
        assertTrue(messages.canToggleGreeting(false))
    }

    @Test fun emptyListIsSuccessfulButCannotEnableGreetings() = runBlocking {
        val messages = SettingsMessages { emptyList() }
        messages.refresh()
        assertFalse(messages.failed)
        assertEquals(emptyList<SavedMessage>(), messages.rows)
        assertFalse(messages.canToggleGreeting(false))
        assertTrue(messages.canToggleGreeting(true))
    }

    @Test(expected = CancellationException::class)
    fun cancellationEscapes() = runBlocking {
        SettingsMessages { throw CancellationException() }.refresh()
    }
}

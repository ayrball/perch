package com.perch.cam.ui

import com.perch.cam.viewer.CameraHttpException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class TextRetryTest {
    private val messages = MessageListState { emptyList() }
    private var writes = 0
    private var confirmations = 0

    private suspend fun store(
        text: String,
        retry: MessageListState.TextRetry? = null,
        failure: IOException? = null
    ): MessageListState.TextRetry? {
        val result = try {
            messages.storeText(text, retry, { confirmations++ }) {
                writes++
                assertEquals(text.trim(), it)
                if (failure != null) throw failure
            }
        } catch (e: IOException) {
            if (e !== failure) throw e
            return null
        }
        assertNull("Expected write failure", failure)
        return result
    }

    @Test fun uncertainWritesRequireFreshConsentForEachMatchingRetry() = runBlocking {
        store(" Hello ", failure = IOException("offline"))
        assertNotNull(store("Hello"))
        messages.refresh()
        val retry = store("Hello ")!!
        assertEquals(1, writes)
        assertEquals(0, confirmations)
        store("Hello", retry, CameraHttpException(503))
        store("Hello", retry)
        val next = store(" Hello")!!
        assertNotSame(retry, next)
        assertEquals(2, writes)
        store("Hello", next)
        store("Hello", next)
        assertEquals(3, writes)
        assertEquals(1, confirmations)
        assertNull(store("Hello"))
        assertEquals(4, writes)
    }

    @Test fun confirmationOnlyAppliesToItsOwnTrimmedText() = runBlocking {
        store("One", failure = CameraHttpException(500))
        val first = store("One")!!
        store("Two", first)
        assertEquals(1, writes)
        store("Two", failure = CameraHttpException(599))
        assertNull(store("one"))
        assertNotNull(store("One"))
        assertNotNull(store("Two"))
        assertEquals(3, writes)
    }

    @Test fun knownRejectionAddsNoWarningButCannotResolveAnEarlierUncertainWrite() = runBlocking {
        store("Hello", failure = CameraHttpException(400))
        assertNull(store("Hello"))
        assertEquals(2, writes)
        store("Hello", failure = IOException())
        val retry = store("Hello")!!
        store("Hello", retry, CameraHttpException(403))
        assertNotNull(store("Hello"))
        assertEquals(4, writes)
    }
}

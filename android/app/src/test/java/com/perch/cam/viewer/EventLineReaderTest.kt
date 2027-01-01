package com.perch.cam.viewer

import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EventLineReaderTest {
    private fun reader(text: String) = EventLineReader(Buffer().writeUtf8(text), {})

    @Test
    fun retainsPrefetchedLinesAndStopsAtCleanEof() {
        val input = reader(":\r\n\r\ndata: first\n\n:\n\ndata: second\r\n")
        for (line in listOf(":", "", "data: first", "", ":", "", "data: second")) {
            assertEquals(line, input.readLine())
        }
        assertNull(input.readLine())
        assertNull(reader("").readLine())
    }

    @Test
    fun countsUtf8BytesIncludingPrefixButExcludingTerminator() {
        val exact = "data: " + "\u00e9".repeat(32765)
        for (end in listOf("\n", "\r\n")) {
            assertEquals(exact, reader(exact + end).readLine())
            assertThrows(IOException::class.java) { reader(exact + "x" + end).readLine() }
            assertThrows(IOException::class.java) { reader(":" + exact + end).readLine() }
        }
    }

    @Test
    fun rejectsPartialAndMalformedLinesWithoutDiagnostics() {
        for (tail in listOf("data: private", "data: private\r", "data: " + "x".repeat(65536))) {
            val input = reader("data: first\n" + tail)
            assertEquals("data: first", input.readLine())
            val error = assertThrows(IOException::class.java) { input.readLine() }
            assertEquals("Cannot read event stream", error.message)
            assertNull(error.cause)
        }
        val malformed = Buffer().writeUtf8("data: ").writeByte(0xc3).writeByte(10)
        assertThrows(IOException::class.java) { EventLineReader(malformed, {}).readLine() }
    }

    @Test
    fun cancelsTricklingReadAndHidesTransportError() {
        val cancelled = CountDownLatch(1)
        val source = object : Source {
            var reads = 0
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (cancelled.await(10, TimeUnit.MILLISECONDS)) throw IOException("private")
                if (++reads > 100) return -1
                sink.writeByte(65)
                return 1
            }
        }
        val input = EventLineReader(source.buffer(), { cancelled.countDown() }, deadlineMs = 150)
        val error = assertThrows(IOException::class.java) { input.readLine() }
        assertTrue(cancelled.await(1, TimeUnit.SECONDS))
        assertTrue(source.reads in 1..100)
        assertEquals("Cannot read event stream", error.message)
        assertNull(error.cause)
    }

    @Test
    fun disarmsDeadlineBetweenLines() {
        val cancelled = CountDownLatch(1)
        val input = EventLineReader(Buffer().writeUtf8(":\ndata: next\n"), { cancelled.countDown() }, 100)
        assertEquals(":", input.readLine())
        assertFalse(cancelled.await(250, TimeUnit.MILLISECONDS))
        assertEquals("data: next", input.readLine())
    }
}

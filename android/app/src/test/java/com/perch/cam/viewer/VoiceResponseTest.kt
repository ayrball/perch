package com.perch.cam.viewer

import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class VoiceResponseTest {
    private val limit = 1024 * 1024

    private fun body(data: ByteArray, length: Long = data.size.toLong()) = object : ResponseBody() {
        private val input = Buffer().write(data)
        override fun contentType() = null
        override fun contentLength() = length
        override fun source() = input
    }

    @Test
    fun acceptsExactLimitWithOrWithoutLength() {
        val data = ByteArray(limit) { it.toByte() }
        assertArrayEquals(data, readVoiceResponse(body(data)))
        assertArrayEquals(data, readVoiceResponse(body(data, -1)))
    }

    @Test
    fun rejectsEmptyAndMismatchedBodies() {
        assertThrows(IOException::class.java) { readVoiceResponse(body(byteArrayOf())) }
        assertThrows(IOException::class.java) { readVoiceResponse(body(byteArrayOf(), -1)) }
        assertThrows(IOException::class.java) { readVoiceResponse(body(byteArrayOf(1), 2)) }
        assertThrows(IOException::class.java) { readVoiceResponse(body(byteArrayOf(1, 2), 1)) }
    }

    @Test
    fun rejectsOversizedLengthBeforeOpeningSource() {
        val response = object : ResponseBody() {
            override fun contentType() = null
            override fun contentLength() = limit + 1L
            override fun source(): BufferedSource = error("Unexpected read")
        }
        assertThrows(IOException::class.java) { readVoiceResponse(response) }
    }

    @Test
    fun stopsBeforeDrainingOversizedUnknownLengthStream() {
        val stream = ByteArray(2 * limit).inputStream()
        val response = object : ResponseBody() {
            private val input = stream.source().buffer()
            override fun contentType() = null
            override fun contentLength() = -1L
            override fun source() = input
        }
        assertThrows(IOException::class.java) { readVoiceResponse(response) }
        assertTrue(stream.available() > 0)
    }
}

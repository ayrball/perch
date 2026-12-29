package com.perch.cam.viewer

import okhttp3.ResponseBody
import okio.BufferedSource
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MetadataResponseTest {
    private val limits = mapOf(
        "/api/hello?challenge=test" to 1_000,
        "/api/status" to 128 * 1024,
        "/api/recordings?limit=50&before=123" to 2 * 1024 * 1024,
        "/api/events?limit=500&from=1&to=2" to 2 * 1024 * 1024,
        "/api/settings" to 256 * 1024,
        "/api/family" to 256 * 1024,
        "/api/messages" to 256 * 1024
    )

    private fun body(length: Long, input: BufferedSource? = null) = object : ResponseBody() {
        override fun contentType() = null
        override fun contentLength() = length
        override fun source() = input ?: error("Unexpected body read")
    }

    private fun read(path: String, data: ByteArray, length: Long = data.size.toLong()) =
        readMetadataResponse(body(length, data.inputStream().source().buffer()), path)

    @Test
    fun acceptsExactByteLimitsAndRejectsOneExtraByte() {
        for ((path, limit) in limits) {
            val json = "[\"\u00e9\"]".padEnd(limit - 1)
            val bytes = json.toByteArray()
            assertEquals(path, limit, bytes.size)
            assertEquals(path, json, read(path, bytes))
            assertEquals(path, json, read(path, bytes, -1))
            assertThrows(IOException::class.java) { read(path, bytes + 32.toByte(), -1) }
            assertThrows(IOException::class.java) { readMetadataResponse(body(limit + 1L), path) }
        }
    }

    @Test
    fun stopsBeforeDrainingUnknownLengthBody() {
        val stream = ByteArray(256 * 1024).inputStream()
        val response = body(-1, stream.source().buffer())
        assertThrows(IOException::class.java) { readMetadataResponse(response, "/api/status") }
        assertTrue(stream.available() > 0)
    }

    @Test
    fun rejectsEmptyAndIncorrectLengths() {
        val path = "/api/messages"
        assertThrows(IOException::class.java) { readMetadataResponse(body(0), path) }
        assertThrows(IOException::class.java) { read(path, byteArrayOf(), -1) }
        assertThrows(IOException::class.java) { read(path, "[]".toByteArray(), 1) }
        assertThrows(IOException::class.java) { read(path, "[]".toByteArray(), 3) }
    }

    @Test
    fun rejectsMalformedAndTruncatedUtf8WithGenericError() {
        for (bytes in listOf(byteArrayOf(34, 0xc3.toByte(), 34), byteArrayOf(0xe2.toByte(), 0x82.toByte()))) {
            val error = assertThrows(IOException::class.java) { read("/api/family", bytes) }
            assertEquals("Unreadable answer", error.message)
        }
    }
}

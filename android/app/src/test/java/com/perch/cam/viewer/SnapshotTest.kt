package com.perch.cam.viewer

import okhttp3.ResponseBody
import okio.BufferedSource
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SnapshotTest {
    private val limit = 2 * 1024 * 1024

    private fun body(length: Long, input: BufferedSource? = null) = object : ResponseBody() {
        override fun contentType() = null
        override fun contentLength() = length
        override fun source() = input ?: error("Unexpected read")
    }

    @Test fun acceptsExactlyTwoMiBWithOrWithoutLength() {
        val data = ByteArray(limit) { it.toByte() }
        for (length in listOf(limit.toLong(), -1L)) {
            assertArrayEquals(data, readSnapshotResponse(body(length, data.inputStream().source().buffer())))
        }
    }

    @Test fun rejectsInvalidLengthBeforeOpeningSource() {
        assertThrows(IOException::class.java) { readSnapshotResponse(body(0)) }
        assertThrows(IOException::class.java) { readSnapshotResponse(body(limit + 1L)) }
    }

    @Test fun rejectsEmptyShortAndOverlongBodies() {
        fun reject(length: Long, actual: Int) {
            val input = ByteArray(actual).inputStream().source().buffer()
            assertThrows(IOException::class.java) { readSnapshotResponse(body(length, input)) }
        }
        reject(-1, 0)
        reject(2, 1)
        reject(1, 2)
        reject(-1, limit + 1)
    }

    @Test fun stopsReadingOversizedUnknownLengthBody() {
        val stream = ByteArray(2 * limit).inputStream()
        assertThrows(IOException::class.java) { readSnapshotResponse(body(-1, stream.source().buffer())) }
        assertTrue(stream.available() > 0)
    }

    @Test fun samplesBothAxesWithoutUpscaling() {
        assertEquals(1, SnapshotDecoder.sampleSize(320, 240, 720))
        assertEquals(1, SnapshotDecoder.sampleSize(480, 720, 720))
        assertEquals(2, SnapshotDecoder.sampleSize(1920, 1080, 960))
        assertEquals(4, SnapshotDecoder.sampleSize(1080, 1920, 720))
        assertEquals(4, SnapshotDecoder.sampleSize(1441, 1, 720))
        assertEquals(8192, SnapshotDecoder.sampleSize(1, 8192, 1))
    }

    @Test fun rejectsInvalidDimensionsBeforeSampling() {
        assertNull(SnapshotDecoder.sampleSize(0, 1, 720))
        assertNull(SnapshotDecoder.sampleSize(1, -1, 720))
        assertNull(SnapshotDecoder.sampleSize(1, 1, 0))
        assertNull(SnapshotDecoder.sampleSize(8193, 1, 720))
        assertNull(SnapshotDecoder.sampleSize(1, 8193, 720))
        assertNull(SnapshotDecoder.sampleSize(Int.MAX_VALUE, Int.MAX_VALUE, 720))
        assertEquals(8, SnapshotDecoder.sampleSize(4000, 4000, 720))
        assertNull(SnapshotDecoder.sampleSize(4000, 4001, 720))
    }
}

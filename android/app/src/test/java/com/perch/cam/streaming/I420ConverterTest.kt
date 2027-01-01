package com.perch.cam.streaming

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class I420ConverterTest {
    private fun value(x: Int, y: Int) = (x * 7 + y * 13 + 3).toByte()

    @Test fun everyOtherByteIsTakenFromPaddedRowsAndAShortLastRow() {
        for ((width, height, step) in listOf(Triple(5, 3, 2), Triple(1, 1, 2), Triple(4, 2, 4))) {
            val stride = width * step + 6
            val dstStride = width + 3
            // Ends right after the last value, as camera planes do.
            val source = ByteBuffer.allocateDirect(stride * (height - 1) + (width - 1) * step + 1)
            for (i in 0 until source.capacity()) source.put(i, 99)
            for (y in 0 until height) for (x in 0 until width) source.put(y * stride + x * step, value(x, y))
            val target = ByteBuffer.allocateDirect(dstStride * height)

            I420Converter.spreadRows(YuvPlane(source, stride, step), target, dstStride, width, height, ByteArray(width * step))

            for (y in 0 until height) for (x in 0 until width) assertEquals(value(x, y), target.get(y * dstStride + x))
            for (y in 0 until height) for (x in width until dstStride) assertEquals("padding stays", 0.toByte(), target.get(y * dstStride + x))
            assertEquals("the camera's buffer is not moved", 0, source.position())
            assertEquals(0, target.position())
        }
    }
}

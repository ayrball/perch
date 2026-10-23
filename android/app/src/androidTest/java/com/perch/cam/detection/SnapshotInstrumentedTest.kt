package com.perch.cam.detection

import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.perch.cam.streaming.YuvPlane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** The NV21 layout must be exactly what Android's JPEG encoder expects. */
@RunWith(AndroidJUnit4::class)
class SnapshotInstrumentedTest {

    @Test
    fun nv21FromCameraPlanesEncodesToAJpegOfTheRightSizeAndColour() {
        val w = 64
        val h = 48
        // Mid-grey luma with neutral chroma: the decoded picture must be grey, not green or pink.
        val y = YuvPlane(ByteBuffer.wrap(ByteArray(w * h) { 128.toByte() }), w, 1)
        val u = YuvPlane(ByteBuffer.wrap(ByteArray(w * h / 4) { 128.toByte() }), w / 2, 1)
        val v = YuvPlane(ByteBuffer.wrap(ByteArray(w * h / 4) { 128.toByte() }), w / 2, 1)

        val nv21 = Nv21.fromPlanes(w, h, y, u, v)
        val out = ByteArrayOutputStream()
        assertTrue(YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 80, out))

        val bmp = BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size())
        assertEquals(w, bmp.width)
        assertEquals(h, bmp.height)
        val px = bmp.getPixel(w / 2, h / 2)
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        assertTrue("expected grey, got $r,$g,$b", maxOf(r, g, b) - minOf(r, g, b) < 12)
    }
}

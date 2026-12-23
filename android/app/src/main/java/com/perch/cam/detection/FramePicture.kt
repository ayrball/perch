package com.perch.cam.detection

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import com.perch.cam.camera.Brightening
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * A copy of one camera frame, so the slow detection can run on its own thread while the camera
 * goes on. One instance is used again and again; only one thread may use it at a time.
 */
class FramePicture {
    private var data = ByteArray(0)
    private val pixels = IntArray(ObjectDetector.INPUT_SIZE * ObjectDetector.INPUT_SIZE)
    private val bitmap = Bitmap.createBitmap(ObjectDetector.INPUT_SIZE, ObjectDetector.INPUT_SIZE, Bitmap.Config.ARGB_8888)
    private var brightening: Brightening? = null
    var width = 0
        private set
    var height = 0
        private set
    var rotation = 0
        private set

    /** Width divided by height of the upright picture. */
    val aspect: Float get() = if (rotation % 180 == 0) width.toFloat() / height else height.toFloat() / width

    fun copyFrom(image: ImageProxy, brighten: Brightening?) {
        width = image.width
        height = image.height
        rotation = image.imageInfo.rotationDegrees
        brightening = brighten
        val luma = width * height
        val size = luma + (width + 1) / 2 * ((height + 1) / 2) * 2
        if (data.size != size) data = ByteArray(size)
        val y = image.planes[0]
        copyRows(y.buffer, y.rowStride, y.pixelStride, 0, 1, width, height)
        copyRows(image.planes[2].buffer, image.planes[2].rowStride, image.planes[2].pixelStride, luma, 2, (width + 1) / 2, (height + 1) / 2)
        copyRows(image.planes[1].buffer, image.planes[1].rowStride, image.planes[1].pixelStride, luma + 1, 2, (width + 1) / 2, (height + 1) / 2)
    }

    private var row = ByteArray(0)

    private fun copyRows(source: ByteBuffer, stride: Int, step: Int, start: Int, outStep: Int, w: Int, h: Int) {
        val buffer = source.duplicate()
        val rowBytes = (w - 1) * step + 1
        if (row.size < rowBytes) row = ByteArray(rowBytes)
        for (r in 0 until h) {
            buffer.position(r * stride)
            val out = start + r * w * outStep
            if (step == 1 && outStep == 1) {
                buffer.get(data, out, w)
            } else {
                buffer.get(row, 0, rowBytes)
                for (c in 0 until w) data[out + c * outStep] = row[c * step]
            }
        }
    }

    /** The part [region] of the upright picture as the detector wants it. Outside is grey. */
    fun crop(region: Box): Bitmap {
        val size = ObjectDetector.INPUT_SIZE
        val lut = brightening
        for (oy in 0 until size) {
            val uy = region.y + region.h * (oy + 0.5f) / size
            for (ox in 0 until size) {
                val ux = region.x + region.w * (ox + 0.5f) / size
                pixels[oy * size + ox] = if (ux < 0f || ux >= 1f || uy < 0f || uy >= 1f) GREY else colourAt(ux, uy, lut)
            }
        }
        bitmap.setPixels(pixels, 0, size, 0, 0, size, size)
        return bitmap
    }

    private fun colourAt(ux: Float, uy: Float, lut: Brightening?): Int {
        val sx: Float
        val sy: Float
        when (rotation) {
            90 -> { sx = uy; sy = 1f - ux }
            180 -> { sx = 1f - ux; sy = 1f - uy }
            270 -> { sx = 1f - uy; sy = ux }
            else -> { sx = ux; sy = uy }
        }
        val px = (sx * width).toInt().coerceIn(0, width - 1)
        val py = (sy * height).toInt().coerceIn(0, height - 1)
        val grey = smoothLuma(sx * width - 0.5f, sy * height - 0.5f)
        val c = width * height + py / 2 * ((width + 1) / 2) * 2 + px / 2 * 2
        var v = data[c].toInt() and 0xFF
        var u = data[c + 1].toInt() and 0xFF
        var luma = grey
        if (lut != null) {
            luma = lut.luma(grey)
            v = lut.chroma[v].toInt() and 0xFF
            u = lut.chroma[u].toInt() and 0xFF
        }
        val r = (luma + 1.402f * (v - 128)).toInt().coerceIn(0, 255)
        val g = (luma - 0.344f * (u - 128) - 0.714f * (v - 128)).toInt().coerceIn(0, 255)
        val b = (luma + 1.772f * (u - 128)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** Between four pixels. Without this, a person far away is too coarse to be recognised. */
    private fun smoothLuma(x: Float, y: Float): Int {
        val x0 = x.toInt().coerceIn(0, width - 2)
        val y0 = y.toInt().coerceIn(0, height - 2)
        val fx = (x - x0).coerceIn(0f, 1f)
        val fy = (y - y0).coerceIn(0f, 1f)
        val i = y0 * width + x0
        val top = (data[i].toInt() and 0xFF) * (1 - fx) + (data[i + 1].toInt() and 0xFF) * fx
        val bottom = (data[i + width].toInt() and 0xFF) * (1 - fx) + (data[i + width + 1].toInt() and 0xFF) * fx
        return (top * (1 - fy) + bottom * fy + 0.5f).toInt()
    }

    /** The whole frame as a JPEG for an alert. */
    fun snapshot(): Snapshot? = try {
        val lut = brightening
        val nv21 = if (lut == null) data else ByteArray(data.size).also { out ->
            val luma = width * height
            for (i in 0 until luma) out[i] = lut.luma[data[i].toInt() and 0xFF]
            for (i in luma until data.size) out[i] = lut.chroma[data[i].toInt() and 0xFF]
        }
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), 80, out)
        Snapshot(out.toByteArray(), rotation)
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val GREY = 0xFF727272.toInt()
    }
}

package com.perch.cam.detection

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import androidx.camera.core.ImageProxy
import com.perch.cam.streaming.YuvPlane
import java.io.ByteArrayOutputStream

/** Interleaves CameraX YUV_420_888 planes into the NV21 layout Android's JPEG encoder takes. */
object Nv21 {
    fun fromPlanes(width: Int, height: Int, y: YuvPlane, u: YuvPlane, v: YuvPlane): ByteArray {
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        val out = ByteArray(width * height + chromaWidth * chromaHeight * 2)
        var o = 0
        for (row in 0 until height) {
            val base = row * y.rowStride
            for (col in 0 until width) out[o++] = y.buffer.get(base + col * y.pixelStride)
        }
        // NV21 is Y followed by interleaved V,U pairs.
        for (row in 0 until chromaHeight) {
            val vBase = row * v.rowStride
            val uBase = row * u.rowStride
            for (col in 0 until chromaWidth) {
                out[o++] = v.buffer.get(vBase + col * v.pixelStride)
                out[o++] = u.buffer.get(uBase + col * u.pixelStride)
            }
        }
        return out
    }
}

/** A JPEG straight from the sensor plus the rotation needed to show it upright. */
class Snapshot(val jpeg: ByteArray, val rotationDegrees: Int)

/** Turns an analysis frame into an upright JPEG for alert notifications and the Alerts list. */
object SnapshotEncoder {
    private const val TAG = "Perch:Snapshot"
    private const val QUALITY = 80

    /**
     * Must be called while [image] is still open, so it runs on the camera's thread; it only does
     * the cheap NV21 -> JPEG step. Call [upright] later on a background thread. Null on failure.
     */
    fun encode(image: ImageProxy): Snapshot? = try {
        val planes = image.planes
        val nv21 = Nv21.fromPlanes(
            image.width, image.height,
            YuvPlane(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride),
            YuvPlane(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride),
            YuvPlane(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride)
        )
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            .compressToJpeg(Rect(0, 0, image.width, image.height), QUALITY, out)
        Snapshot(out.toByteArray(), image.imageInfo.rotationDegrees)
    } catch (e: Exception) {
        Log.w(TAG, "Could not encode snapshot", e)
        null
    }

    /** Decode, rotate and re-encode: tens of milliseconds at 720p, so never on the main thread. */
    fun upright(snapshot: Snapshot): ByteArray = try {
        rotate(snapshot.jpeg, snapshot.rotationDegrees)
    } catch (e: Exception) {
        Log.w(TAG, "Could not rotate snapshot", e)
        snapshot.jpeg
    }

    private fun rotate(jpeg: ByteArray, degrees: Int): ByteArray {
        if (degrees == 0) return jpeg
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
        val out = ByteArrayOutputStream()
        rotated.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
        if (rotated !== src) rotated.recycle()
        src.recycle()
        return out.toByteArray()
    }
}

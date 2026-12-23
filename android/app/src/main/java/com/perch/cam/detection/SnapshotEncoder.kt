package com.perch.cam.detection

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import java.io.ByteArrayOutputStream

/** A JPEG straight from the sensor plus the rotation needed to show it upright. */
class Snapshot(val jpeg: ByteArray, val rotationDegrees: Int)

/** Turns an analysis frame into an upright JPEG for alert notifications and the Alerts list. */
object SnapshotEncoder {
    private const val TAG = "Perch:Snapshot"
    private const val QUALITY = 80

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

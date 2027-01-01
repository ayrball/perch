package com.perch.cam.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory

internal object SnapshotDecoder {
    private const val MAX_EDGE = 8192
    private const val MAX_PIXELS = 16_000_000L

    internal fun sampleSize(width: Int, height: Int, maxEdge: Int): Int? {
        if (maxEdge <= 0 || width !in 1..MAX_EDGE || height !in 1..MAX_EDGE) return null
        if (width.toLong() * height > MAX_PIXELS) return null

        // JPEG decoding can round either dimension up. Use powers of two supported by BitmapFactory.
        var sample = 1
        while (maxOf(width, height) > maxEdge.toLong() * sample) sample *= 2
        return sample
    }

    fun decode(jpeg: ByteArray, maxEdge: Int): Bitmap? {
        if (maxEdge <= 0 || jpeg.size < 4 || jpeg.size > MAX_SNAPSHOT_BYTES) return null
        // BitmapFactory can return a partial picture for a truncated JPEG.
        if (jpeg[0] != 0xff.toByte() || jpeg[1] != 0xd8.toByte() ||
            jpeg[jpeg.lastIndex - 1] != 0xff.toByte() || jpeg.last() != 0xd9.toByte()
        ) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outMimeType != "image/jpeg") return null
        val sample = sampleSize(bounds.outWidth, bounds.outHeight, maxEdge) ?: return null
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
    }
}

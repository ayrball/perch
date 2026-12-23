package com.perch.cam.viewer

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.ByteArrayOutputStream

object PairingQr {
    fun matrix(text: String): BitMatrix = QRCodeWriter().encode(
        text, BarcodeFormat.QR_CODE, 0, 0,
        mapOf(EncodeHintType.MARGIN to 3, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L)
    )

    fun png(text: String, cell: Int = 8): ByteArray {
        val m = matrix(text)
        val size = m.width * cell
        val pixels = IntArray(size * size) { if (m[it % size / cell, it / size / cell]) Color.BLACK else Color.WHITE }
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }
}

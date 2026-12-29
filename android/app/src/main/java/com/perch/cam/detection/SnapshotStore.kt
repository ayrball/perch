package com.perch.cam.detection

import android.util.Log
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.OutputStream

internal class SnapshotStore(
    private val directoryProvider: () -> File?,
    private val writeBytes: (OutputStream, ByteArray) -> Unit
) {
    constructor(directoryProvider: () -> File?) : this(directoryProvider, { stream, bytes -> stream.write(bytes) })

    constructor(directory: File) : this({ directory })

    constructor(directory: File, writeBytes: (OutputStream, ByteArray) -> Unit) : this({ directory }, writeBytes)

    fun write(jpeg: ByteArray): File? {
        var created: File? = null
        try {
            val directory = checkNotNull(directoryProvider())
            directory.mkdirs()
            val file = File.createTempFile("alert_", ".jpg", directory)
            created = file
            file.outputStream().use { writeBytes(it, jpeg) }
            return file
        } catch (e: Exception) {
            created?.discardSnapshot()
            if (e is CancellationException) throw e
            Log.w(TAG, "Could not save snapshot")
            return null
        }
    }
}

private const val TAG = "Perch:AlertManager"

internal fun File.discardSnapshot() {
    val deleted = try {
        delete()
    } catch (_: SecurityException) {
        false
    }
    if (!deleted) Log.w(TAG, "Could not delete snapshot")
}

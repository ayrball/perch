package com.perch.cam.backup

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.channels.Channels
import kotlin.coroutines.CoroutineContext

/**
 * Read a provider once. Validate the complete private copy before asking for an MP4 destination.
 * The caller owns the key. A cancelled picker returns false without opening any output.
 */
internal suspend fun recoverDocument(
    resolver: ContentResolver,
    cache: File,
    input: Uri,
    key: ByteArray,
    chooseDestination: suspend () -> Uri?
): Boolean = withContext(Dispatchers.IO) {
    val temp = File.createTempFile("recover-", ".perch", cache)
    var unlinked = false
    try {
        RandomAccessFile(temp, "rw").use { encrypted ->
            // Keep the descriptor until completion. Android reclaims the unlinked file even
            // if it kills this process while a cloud picker is on screen.
            unlinked = temp.delete()
            val job = coroutineContext
            checkNotNull(resolver.openAssetFileDescriptor(input, "r")).use { asset ->
                val incoming = pipeWaiter(asset.parcelFileDescriptor, OsConstants.POLLIN, job)
                asset.createInputStream().use { source ->
                    val block = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        incoming?.invoke()
                        val n = source.read(block)
                        if (n < 0) break
                        encrypted.write(block, 0, n)
                    }
                }
            }
            fun readClip(consume: (ByteArray, Int, Int) -> Unit) {
                encrypted.seek(0)
                val sink = object : OutputStream() {
                    override fun write(b: Int) = consume(byteArrayOf(b.toByte()), 0, 1)
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        job.ensureActive()
                        consume(bytes, offset, length)
                    }
                }
                ProtectedClip.decrypt(Channels.newInputStream(encrypted.channel), sink, key)
            }
            readClip { _, _, _ -> }
            val dest = withContext(Dispatchers.Main.immediate) { chooseDestination() }
                ?: return@withContext false
            ensureActive()
            require(dest != input) { "Choose a different output file" }
            checkNotNull(resolver.openFileDescriptor(dest, "w")).use { descriptor ->
                writeRecovered(descriptor) { output ->
                    val outgoing = pipeWaiter(descriptor, OsConstants.POLLOUT, job)
                    if (outgoing == null) readClip(output::write)
                    else readClip { bytes, offset, length ->
                        // Write at most one pipe block per readiness check.
                        var sent = 0
                        while (sent < length) {
                            outgoing()
                            val n = minOf(4096, length - sent)
                            output.write(bytes, offset + sent, n)
                            sent += n
                        }
                    }
                    ensureActive()
                }
            }
            true
        }
    } finally {
        if (!unlinked) temp.delete()
    }
}

/** A provider pipe can stay open indefinitely when its network stops. Check cancellation while waiting. */
internal fun pipeWaiter(
    descriptor: ParcelFileDescriptor, event: Int, context: CoroutineContext
): (() -> Unit)? {
    if (descriptor.statSize >= 0) return null
    val poll = arrayOf(StructPollfd().apply {
        fd = descriptor.fileDescriptor
        events = event.toShort()
    })
    return {
        while (true) {
            context.ensureActive()
            try {
                if (Os.poll(poll, 200) > 0) break
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EINTR) throw e
            }
        }
        context.ensureActive()
    }
}

/** Only roll back through the descriptor we already opened. Never delete or reopen a provider URI. */
internal fun writeRecovered(descriptor: ParcelFileDescriptor, write: (FileOutputStream) -> Unit) {
    val empty = descriptor.statSize == 0L
    ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
        try {
            write(output)
            output.flush()
        } catch (failure: Exception) {
            if (empty) runCatching { output.channel.truncate(0) }
            // A cloud provider may expose a pipe instead of a seekable file.
            runCatching { descriptor.closeWithError("MP4 recovery interrupted") }
            throw failure
        }
    }
}

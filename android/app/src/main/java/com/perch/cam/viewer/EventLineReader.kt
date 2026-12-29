package com.perch.cam.viewer

import okio.AsyncTimeout
import okio.BufferedSource
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

private const val MAX_LINE_BYTES = 64L * 1024

/** Keep one source across reads. Only a complete LF or CRLF line resets the budget. */
internal class EventLineReader(
    private val source: BufferedSource,
    cancel: () -> Unit,
    deadlineMs: Long = 120_000L
) {
    private val timer = object : AsyncTimeout() {
        override fun timedOut() = cancel()
    }.apply { timeout(deadlineMs, TimeUnit.MILLISECONDS) }

    fun readLine(): String? {
        val start = System.nanoTime()
        timer.enter()
        val expired: Boolean
        val line = try {
            readBoundedLine()
        } catch (_: IOException) {
            // Transport errors and line diagnostics can contain private bytes.
            throw IOException("Cannot read event stream")
        } finally {
            expired = timer.exit()
        }
        // The watchdog thread may have been late.
        if (expired || System.nanoTime() - start >= timer.timeoutNanos()) throw IOException("Cannot read event stream")
        return line
    }

    private fun readBoundedLine(): String? {
        var lf = source.indexOf('\n'.code.toByte(), 0L, MAX_LINE_BYTES + 1)
        if (lf == -1L) {
            if (source.buffer.size == 0L) return null
            // Only a trailing CR at the limit can justify waiting for one more byte.
            if (source.buffer.size <= MAX_LINE_BYTES || source.buffer[MAX_LINE_BYTES] != '\r'.code.toByte() ||
                !source.request(MAX_LINE_BYTES + 2) || source.buffer[MAX_LINE_BYTES + 1] != '\n'.code.toByte()
            ) throw IOException()
            lf = MAX_LINE_BYTES + 1
        }
        val crlf = lf > 0 && source.buffer[lf - 1] == '\r'.code.toByte()
        val size = if (crlf) lf - 1 else lf
        val bytes = source.readByteArray(size)
        source.skip(if (crlf) 2L else 1L)
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    }
}

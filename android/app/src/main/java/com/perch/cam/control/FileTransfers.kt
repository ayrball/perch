package com.perch.cam.control

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Sends clips and snapshots on their own threads, so a slow download never blocks the API. */
internal class FileTransfers(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {

    private class Transfer(val socket: Socket, val authorization: String, @Volatile var lastProgressMs: Long)

    private val active = ConcurrentHashMap.newKeySet<Transfer>()
    private val pool = ThreadPoolExecutor(0, MAX_TRANSFERS, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "perch-transfer").apply { isDaemon = true }
    }

    /** Takes over [socket] and closes it when done. Returns false when every slot is busy. */
    fun send(socket: Socket, head: ByteArray, file: File, range: ByteRange, authorization: String): Boolean {
        val transfer = Transfer(socket, authorization, clock())
        active.add(transfer)
        return try {
            pool.execute { run(transfer, head, file, range) }
            true
        } catch (e: RejectedExecutionException) {
            active.remove(transfer)
            false
        }
    }

    private fun run(transfer: Transfer, head: ByteArray, file: File, range: ByteRange) {
        try {
            transfer.socket.use { s ->
                val out = s.getOutputStream()
                out.write(head)
                RandomAccessFile(file, "r").use { input ->
                    input.seek(range.first)
                    val buffer = ByteArray(BUFFER_BYTES)
                    var left = range.length
                    while (left > 0) {
                        val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        transfer.lastProgressMs = clock()
                        left -= n
                    }
                }
                out.flush()
            }
        } catch (_: IOException) {
            // The player closed the connection, which it does on every seek.
        } finally {
            active.remove(transfer)
        }
    }

    /** Java sockets have no write timeout: a client that stopped reading is cut off here instead. */
    fun dropStalled() {
        val limit = clock() - STALL_MS
        active.filter { it.lastProgressMs < limit }.forEach { runCatching { it.socket.close() } }
    }

    fun unauthorizedSockets(isAuthorized: (String) -> Boolean): List<Socket> =
        active.mapNotNull { if (isAuthorized(it.authorization)) null else it.socket }

    fun stop() = active.forEach { runCatching { it.socket.close() } }

    private companion object {
        const val MAX_TRANSFERS = 12
        const val BUFFER_BYTES = 64 * 1024
        const val STALL_MS = 60_000L
    }
}

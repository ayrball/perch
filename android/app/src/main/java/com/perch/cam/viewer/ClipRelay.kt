package com.perch.cam.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Response
import okio.buffer
import okio.sink
import okio.source
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val MAX_TRANSFERS = 4

internal typealias ClipRequest = suspend (range: String?, send: (Response) -> Unit) -> Unit

/**
 * VideoView controls its own HTTP connections, including retries and seeks. Give it only a
 * temporary loopback URL. Only CameraClient knows the camera address and credentials.
 */
internal suspend fun withClipRelay(request: ClipRequest, play: suspend (String) -> Unit) = coroutineScope {
    val path = "/${UUID.randomUUID()}/clip.mp4"
    // Keep one slot for validating the next seek, even when all camera reads are stalled.
    val slots = Semaphore(MAX_TRANSFERS + 1)
    val admission = Mutex()
    val transfers = ArrayDeque<Job>()
    val server = ServerSocket()
    try {
        withContext(Dispatchers.IO) { server.bind(InetSocketAddress("127.0.0.1", 0), 4) }
        val listener = launch(Dispatchers.IO) {
            while (isActive) {
                slots.acquire()
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    if (isActive) throw e
                    break
                }
                launch {
                    // Interrupt a stalled local reader or writer when the player goes away.
                    val closer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally { runCatching { socket.close() } }
                    }
                    try {
                        val range = readClipRange(socket, path)
                        val transfer = coroutineContext.job
                        admission.withLock {
                            transfers.removeAll { it.isCompleted }
                            // A player can abandon a seek before the camera sends any bytes.
                            // Only a valid request can evict it. Finish cancellation before reuse.
                            if (transfers.size == MAX_TRANSFERS) transfers.removeFirst().cancelAndJoin()
                            transfers.addLast(transfer)
                        }
                        serveClip(socket, range, request)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A seek can drop an earlier connection. Never forward camera errors.
                    } finally {
                        closer.cancel()
                    }
                }.invokeOnCompletion {
                    runCatching { socket.close() }
                    slots.release()
                }
            }
        }
        try {
            play("http://127.0.0.1:${server.localPort}$path")
        } finally {
            listener.cancel()
        }
    } finally {
        server.close()
    }
}

private val singleRange = Regex("""bytes=(?:[0-9]{1,19}-[0-9]{0,19}|-[0-9]{1,19})""")
private val contentRange = Regex("""bytes [0-9]+-[0-9]+/[0-9]+""")

private fun readClipRange(socket: Socket, path: String): String? {
    val input = socket.source().buffer()
    input.timeout().deadline(3, TimeUnit.SECONDS)
    val first = input.readUtf8LineStrict(256)
    if (first != "GET $path HTTP/1.1" && first != "GET $path HTTP/1.0") throw IOException()
    var range: String? = null
    for (index in 0..32) {
        val line = input.readUtf8LineStrict(2048)
        if (line.isEmpty()) break
        if (index == 32) throw IOException()
        if (line.startsWith("Range:", ignoreCase = true)) {
            val value = line.substringAfter(':').trim()
            if (range != null || !singleRange.matches(value)) throw IOException()
            range = value
        }
    }
    return range
}

private suspend fun serveClip(socket: Socket, range: String?, request: ClipRequest) {
    request(range) { response ->
        val body = response.body ?: throw IOException()
        val length = body.contentLength()
        if (length <= 0) throw IOException()
        val output = socket.sink().buffer()
        output.timeout().timeout(60, TimeUnit.SECONDS)
        when (response.code) {
            200 -> output.writeUtf8("HTTP/1.1 200 OK\r\n")
            206 -> {
                val part = response.header("Content-Range") ?: throw IOException()
                if (!contentRange.matches(part)) throw IOException()
                output.writeUtf8("HTTP/1.1 206 Partial Content\r\nContent-Range: $part\r\n")
            }
            else -> throw IOException()
        }
        output.writeUtf8("Content-Type: video/mp4\r\nContent-Length: $length\r\nAccept-Ranges: bytes\r\n")
        output.writeUtf8("Connection: close\r\nCache-Control: no-store\r\n\r\n")
        output.flush()
        output.writeAll(body.source())
        output.flush()
    }
}

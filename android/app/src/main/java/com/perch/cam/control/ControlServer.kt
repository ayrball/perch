package com.perch.cam.control

import android.util.Log
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A deliberately tiny HTTP/1.1 server for the control API: one request per connection,
 * hard limits on header and body size, short socket timeouts and a bounded worker pool, so a
 * misbehaving client on the LAN cannot tie the phone up. Every request except CORS preflights
 * needs the bearer token (checked by [ControlApi]).
 */
class ControlServer(
    private val api: ControlApi,
    private val port: Int,
    private val throttle: AuthThrottle = AuthThrottle(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Total time a client gets to send one complete request. */
    private val requestDeadlineMs: Long = 10_000L,
    /** The built-in viewer web page, or null to serve only the API. */
    private val pages: StaticPages? = null,
    /** Its wrong codes are not counted: this phone itself, where the tunnels of viewers end. */
    private val uncountedPeer: String? = "127.0.0.1"
) {
    private val tag = "Perch:ControlServer"

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ThreadPoolExecutor? = null
    private val transfers = FileTransfers()
    private val streams = EventStreams()
    private val admission = Any()

    /** Sends a new event to every viewer that is connected. */
    fun announce(json: String) = streams.send(json)

    /** Keep each download and alert stream that still has access. */
    fun dropViewers() {
        val (downloads, alerts) = synchronized(admission) {
            transfers.unauthorizedSockets(::isAuthorized) to streams.cancelUnauthorized(api::canStreamEvents)
        }
        // Preserve download cancellation priority even if an alert socket blocks on close.
        downloads.forEach { runCatching { it.close() } }
        alerts.forEach { it.close() }
    }

    private fun isAuthorized(authorization: String): Boolean =
        api.isAuthorized(mapOf("authorization" to authorization))

    val isRunning: Boolean get() = serverSocket?.isClosed == false

    /** Starts listening; returns false if the port is unavailable. */
    @Synchronized
    fun start(): Boolean {
        if (isRunning) return true
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
            synchronized(admission) { serverSocket = socket }
            // core == max: a ThreadPoolExecutor only grows past its core size when the queue is
            // full, so core 0 would serve everyone through a single worker thread.
            workers = ThreadPoolExecutor(
                MAX_WORKERS, MAX_WORKERS, 30, TimeUnit.SECONDS, ArrayBlockingQueue(MAX_QUEUED)
            ) { r -> Thread(r, "perch-control-worker").apply { isDaemon = true } }.apply {
                allowCoreThreadTimeOut(true)
            }
            acceptThread = Thread({ acceptLoop(socket) }, "perch-control-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(tag, "Control API listening on port $port")
            true
        } catch (e: IOException) {
            Log.e(tag, "Could not start control API on port $port", e)
            false
        }
    }

    @Synchronized
    fun stop() {
        val (server, alerts) = synchronized(admission) {
            val current = serverSocket
            serverSocket = null
            current to streams.cancelAll()
        }
        try {
            server?.close()
        } catch (_: IOException) {
        }
        workers?.shutdownNow()
        workers = null
        transfers.stop()
        alerts.forEach { it.close() }
        acceptThread = null
        Log.i(tag, "Control API stopped")
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                break // closed by stop()
            }
            try {
                workers?.execute { handleConnection(server, client) } ?: client.close()
            } catch (e: RejectedExecutionException) {
                client.close() // overloaded: shed load
            }
        }
    }

    private fun handleConnection(server: ServerSocket, socket: Socket) {
        var handedOver = false
        socket.let { s ->
            try {
                s.soTimeout = SOCKET_TIMEOUT_MS
                val peer = s.inetAddress?.hostAddress ?: "unknown"
                val reply = respond(s.getInputStream(), peer)
                if (reply.stream || reply.file != null) {
                    val failure = handoff(server, s, reply)
                    handedOver = failure == null
                    if (failure != null) s.getOutputStream().write(failure.head)
                } else {
                    s.getOutputStream().apply {
                        write(reply.head)
                        flush()
                    }
                }
            } catch (e: IOException) {
                Log.d(tag, "Connection dropped: ${e.message}")
            } catch (e: Exception) {
                Log.e(tag, "Unexpected error handling request", e)
            } finally {
                if (!handedOver) runCatching { s.close() }
            }
        }
    }

    /** Return null once the transfer or stream owns the socket. */
    private fun handoff(server: ServerSocket, socket: Socket, reply: Reply): Reply? {
        if (reply.file != null) transfers.dropStalled()
        val stream = synchronized(admission) {
            // A worker can outlive stop() and a subsequent start() on this same instance.
            if (serverSocket !== server || server.isClosed) {
                return http(503, """{"error":"Server stopped"}""")
            }
            val authorization = reply.authorization
            if (authorization == null || !isAuthorized(authorization)) {
                return http(401, """{"error":"Unauthorized"}""")
            }
            if (reply.file != null) {
                // Only enqueue here. The transfer thread does all writes.
                if (transfers.send(socket, reply.head, reply.file, reply.range!!, authorization)) return null
                return http(503, """{"error":"Too many downloads"}""")
            }
            if (!api.canStreamEvents(authorization)) {
                return http(403, """{"error":"This family code does not allow that"}""")
            }
            streams.prepare(socket, authorization)
        }
        // Opening can close an older socket. Never do that under the admission lock.
        stream.open(reply.head)
        return null
    }

    /** [head] is the complete response, unless [file] follows it. */
    private class Reply(
        val head: ByteArray,
        val file: File? = null,
        val range: ByteRange? = null,
        val stream: Boolean = false,
        val authorization: String? = null
    )

    private fun respond(input: InputStream, peer: String): Reply {
        val request = try {
            readRequest(input, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestDeadlineMs))
        } catch (e: BadRequest) {
            return http(e.status, """{"error":"${e.message}"}""")
        }

        if (request.method == "OPTIONS") return preflight()

        // The viewer page itself holds no secrets; everything it then asks for needs the token.
        if (!request.path.startsWith("/api/")) return staticPage(request)

        val now = clock()
        // Viewers on other networks all come through the tunnel, which only opens for the right
        // code. One of them with an old code must not lock out the others.
        val counted = peer != uncountedPeer && request.path != ControlApi.HELLO_PATH
        if (counted && throttle.isBlocked(peer, now)) {
            return http(429, """{"error":"Too many failed attempts, try again in a minute"}""")
        }

        val authorized = api.isAuthorized(request.headers)
        if (!counted) Unit
        else if (!authorized) {
            throttle.recordFailure(peer, now)
        } else {
            throttle.recordSuccess(peer)
        }

        val result = runBlocking {
            try {
                api.handle(request)
            } catch (e: Exception) {
                Log.e(tag, "Handler failed for ${request.method} ${request.path}", e)
                ControlApi.Response(500, """{"error":"Internal error"}""")
            }
        }
        val authorization = request.headers["authorization"]
        if (result.stream) return Reply(
            build(200, result.contentType, null, emptyList()), stream = true, authorization = authorization
        )
        return result.file?.let { fileReply(it, result.contentType, request.headers["range"], authorization) }
            ?: http(result.status, result.body, result.contentType, result.headers)
    }

    private fun staticPage(request: ControlApi.Request): Reply {
        if (request.method != "GET") return http(405, """{"error":"Use GET for this address"}""")
        val asset = pages?.open(request.path) ?: return http(404, """{"error":"Not found"}""")
        return Reply(build(200, asset.contentType, asset.bytes.size.toLong(), PAGE_HEADERS) + asset.bytes)
    }

    private fun fileReply(file: File, contentType: String, rangeHeader: String?, authorization: String?): Reply {
        val size = file.length()
        if (!file.isFile || size == 0L) return http(404, """{"error":"Not found"}""")
        val range = when (val parsed = ByteRange.parse(rangeHeader, size)) {
            is ByteRange.Parsed.Whole -> ByteRange(0, size - 1)
            is ByteRange.Parsed.Part -> parsed.range
            is ByteRange.Parsed.Unsatisfiable ->
                return http(416, """{"error":"Range not satisfiable"}""", headers = listOf("Content-Range: bytes */$size"))
        }
        val partial = rangeHeader != null && range.length != size
        val headers = buildList {
            add("Accept-Ranges: bytes")
            if (partial) add("Content-Range: bytes ${range.first}-${range.last}/$size")
        }
        return Reply(build(if (partial) 206 else 200, contentType, range.length, headers), file, range,
            authorization = authorization)
    }

    private class BadRequest(val status: Int, message: String) : Exception(message)

    private fun readRequest(input: InputStream, deadlineNs: Long): ControlApi.Request {
        val head = readHead(input, deadlineNs)
        val lines = head.split("\r\n")
        val parts = lines.firstOrNull()?.split(" ") ?: throw BadRequest(400, "Malformed request")
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw BadRequest(400, "Malformed request line")

        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val idx = line.indexOf(':')
            if (idx <= 0) throw BadRequest(400, "Malformed header")
            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        if (headers.containsKey("transfer-encoding")) throw BadRequest(400, "Chunked bodies are not supported")

        val target = parts[1]
        val queryStart = target.indexOf('?')
        val path = if (queryStart >= 0) target.substring(0, queryStart) else target
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length < 0 || length > ControlApi.maxBodyBytes(path)) throw BadRequest(413, "Body too large")
        val body = if (length > 0) String(readExactly(input, length, deadlineNs), Charsets.UTF_8) else ""

        val query = if (queryStart >= 0) parseQuery(target.substring(queryStart + 1)) else emptyMap()

        return ControlApi.Request(parts[0].uppercase(), path, query, headers, body)
    }

    /** Reads up to and including the blank line that ends the headers, byte by byte (bounded). */
    private fun readHead(input: InputStream, deadlineNs: Long): String {
        val buf = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (true) {
            checkDeadline(deadlineNs)
            val b = try {
                input.read()
            } catch (e: java.net.SocketTimeoutException) {
                throw BadRequest(408, "Request timed out")
            }
            if (b < 0) throw BadRequest(400, "Unexpected end of request")
            buf.write(b)
            if (buf.size() > MAX_HEAD_BYTES) throw BadRequest(431, "Headers too large")
            matched = if (b.toByte() == terminator[matched]) matched + 1 else if (b.toByte() == terminator[0]) 1 else 0
            if (matched == terminator.size) break
        }
        return String(buf.toByteArray(), Charsets.ISO_8859_1).removeSuffix("\r\n\r\n")
    }

    private fun readExactly(input: InputStream, length: Int, deadlineNs: Long): ByteArray {
        val data = ByteArray(length)
        var read = 0
        while (read < length) {
            checkDeadline(deadlineNs)
            val n = try {
                input.read(data, read, length - read)
            } catch (e: java.net.SocketTimeoutException) {
                throw BadRequest(408, "Request timed out")
            }
            if (n < 0) throw BadRequest(400, "Unexpected end of body")
            read += n
        }
        return data
    }

    /** The socket timeout is per read, so a client dribbling one byte at a time needs a total limit. */
    private fun checkDeadline(deadlineNs: Long) {
        if (System.nanoTime() > deadlineNs) throw BadRequest(408, "Request timed out")
    }

    private fun parseQuery(raw: String): Map<String, String> =
        raw.split('&').filter { it.isNotEmpty() }.associate { pair ->
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) pair.substring(0, idx) else pair
            val value = if (idx >= 0) pair.substring(idx + 1) else ""
            URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
        }

    private fun preflight() = http(
        204, "",
        headers = listOf(
            "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS",
            "Access-Control-Allow-Headers: Authorization, Content-Type, Range",
            // Chrome requires this for a public/https page calling a private LAN address.
            "Access-Control-Allow-Private-Network: true",
            "Access-Control-Max-Age: 600"
        )
    )

    private fun http(
        status: Int,
        body: String,
        contentType: String = ControlApi.JSON,
        headers: List<String> = emptyList()
    ): Reply {
        val payload = body.toByteArray(Charsets.UTF_8)
        return Reply(build(status, contentType, payload.size.toLong(), headers) + payload)
    }

    private fun build(status: Int, contentType: String, length: Long?, extra: List<String>): ByteArray =
        buildString {
            append("HTTP/1.1 $status ${reason(status)}\r\n")
            append("Content-Type: $contentType\r\n")
            if (length != null) append("Content-Length: $length\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            // The bearer token, not the origin, is what protects the API.
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Expose-Headers: Location, Content-Range\r\n")
            extra.forEach { append(it).append("\r\n") }
            append("\r\n")
        }.toByteArray(Charsets.ISO_8859_1)

    private fun reason(status: Int) = when (status) {
        200 -> "OK"
        201 -> "Created"
        204 -> "No Content"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        408 -> "Request Timeout"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        413 -> "Payload Too Large"
        416 -> "Range Not Satisfiable"
        429 -> "Too Many Requests"
        431 -> "Request Header Fields Too Large"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    private companion object {
        const val SOCKET_TIMEOUT_MS = 5_000
        const val MAX_HEAD_BYTES = 8 * 1024
        const val MAX_WORKERS = 4
        const val MAX_QUEUED = 8
        val PAGE_HEADERS = listOf(
            // The page talks to other paired phones, so it may connect anywhere, but only runs its own code.
            "Content-Security-Policy: default-src 'self'; connect-src *; img-src 'self' blob: data:; " +
                "media-src 'self' blob:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'",
            "Referrer-Policy: no-referrer"
        )
    }
}

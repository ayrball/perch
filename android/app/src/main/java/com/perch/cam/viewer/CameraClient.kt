package com.perch.cam.viewer

import com.perch.cam.control.RemoteSettings
import com.perch.cam.util.MiniJson
import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** The camera answered, but not with success. */
class CameraHttpException(val status: Int, message: String) : IOException(message)

/**
 * Talks to one paired camera. It can have several addresses (home Wi-Fi, Tailscale), so the first
 * one that answers as the right camera is used until it stops working.
 */
class CameraClient(private val connectTimeoutMs: Int = 3_000, private val camera: () -> PairedCamera) {

    private class Refusal(val token: String, val untilNs: Long)

    @Volatile
    private var host: String? = null

    /**
     * Addresses that refused our code. The camera blocks an address after 5 wrong codes in a
     * minute, so nothing here asks again until the wait is over or the camera is scanned again.
     */
    private val refusals = ConcurrentHashMap<String, Refusal>()

    val token: String get() = camera().token

    /** Null until an address has answered. */
    fun url(path: String): String? = host?.let { address(it, path) }

    private fun address(host: String, path: String) = "http://$host:${camera().port}$path"

    suspend fun status(): CameraStatus {
        host?.let { current ->
            try {
                return statusFrom(current)
            } catch (e: CameraHttpException) {
                throw e // reached it: another address would say the same
            } catch (e: IOException) {
                host = null
            }
        }
        return findHost()
    }

    private suspend fun statusFrom(host: String): CameraStatus {
        val m = MiniJson.parseObject(request(host, "GET", "/api/status")) ?: throw IOException("Unreadable answer")
        val status = CameraStatus.from(m) ?: throw IOException("Unreadable answer")
        // After a router hands out addresses again, another camera can sit on this one's address.
        if (status.cameraId != camera().id) throw IOException("A different camera answered")
        return status
    }

    private suspend fun findHost(): CameraStatus = coroutineScope {
        val hosts = camera().hosts
        val results = Channel<Pair<String, Result<CameraStatus>>>(hosts.size)
        hosts.forEach { h ->
            async {
                val r = try {
                    Result.success(statusFrom(h))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
                results.send(h to r)
            }
        }
        var problem: Throwable? = null
        repeat(hosts.size) {
            val (h, result) = results.receive()
            result.onSuccess { status ->
                host = h
                coroutineContext.cancelChildren()
                return@coroutineScope status
            }.onFailure { if (problem !is CameraHttpException) problem = it }
        }
        throw problem ?: IOException("No address to try")
    }

    private suspend fun currentHost(): String = host ?: run { status(); host ?: throw IOException("Camera not reachable") }

    /** Everything in the time range, newest first, however many there are. */
    suspend fun events(from: Long, to: Long): List<CameraEvent> {
        val id = camera().id
        val all = LinkedHashMap<Long, CameraEvent>()
        var end = to
        for (page in 1..MAX_PAGES) {
            val body = request(currentHost(), "GET", "/api/events?limit=$PAGE_SIZE&from=$from&to=$end")
            val rows = MiniJson.parseObject("{\"events\":$body}")?.get("events") as? List<*> ?: throw IOException("Unreadable answer")
            @Suppress("UNCHECKED_CAST")
            val events = rows.mapNotNull { (it as? Map<String, Any?>)?.let { m -> CameraEvent.from(id, m) } }
            events.forEach { all[it.id] = it }
            val oldest = events.minOfOrNull { it.timestamp }
            if (rows.size < PAGE_SIZE || oldest == null || oldest + 1 >= end) break
            end = oldest + 1 // the same millisecond can hold more than one event
        }
        return all.values.toList()
    }

    suspend fun settings(): RemoteSettings = parseSettings(request(currentHost(), "GET", "/api/settings"))

    /** [change] comes from [RemoteSettings.difference]. */
    suspend fun changeSettings(change: Map<String, Any?>): RemoteSettings =
        parseSettings(request(currentHost(), "POST", "/api/settings", MiniJson.stringify(change)))

    private fun parseSettings(json: String) =
        MiniJson.parseObject(json)?.let(RemoteSettings::fromJson) ?: throw IOException("Unreadable answer")

    suspend fun messages(): List<SavedMessage> =
        rows(request(currentHost(), "GET", "/api/messages")).mapNotNull(SavedMessage::fromMap)

    suspend fun addTextMessage(text: String) {
        request(currentHost(), "POST", "/api/messages", MiniJson.stringify(mapOf("text" to text)))
    }

    suspend fun addVoiceMessage(name: String, audio: ByteArray, seconds: Int) {
        val body = mapOf("name" to name, "seconds" to seconds, "audio" to java.util.Base64.getEncoder().encodeToString(audio))
        request(currentHost(), "POST", "/api/messages", MiniJson.stringify(body))
    }

    suspend fun removeMessage(id: String) { request(currentHost(), "DELETE", "/api/messages/$id") }
    suspend fun playMessage(id: String) = action("/api/messages/$id/play", "")
    suspend fun say(text: String) = action("/api/say", MiniJson.stringify(mapOf("text" to text)))

    private fun rows(json: String): List<Map<*, *>> =
        (MiniJson.parseObject("{\"rows\":$json}")?.get("rows") as? List<*>)?.filterIsInstance<Map<*, *>>()
            ?: throw IOException("Unreadable answer")

    /**
     * Waits for new events and hands over each one. Returns or throws when the connection ends.
     * [onOpen] runs when the camera has accepted it.
     */
    suspend fun watchEvents(onOpen: suspend () -> Unit, onEvent: suspend (CameraEvent) -> Unit) = withContext(Dispatchers.IO) {
        val conn = open(currentHost(), "GET", "/api/events/stream")
        // Reading blocks its thread; only closing the connection ends it early.
        val closer = launch { try { awaitCancellation() } finally { conn.disconnect() } }
        try {
            conn.readTimeout = STREAM_SILENCE_MS
            failOnError(conn)
            onOpen()
            conn.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    ensureActive()
                    if (!line.startsWith("data: ")) continue
                    MiniJson.parseObject(line.removePrefix("data: "))?.let { CameraEvent.from(camera().id, it) }?.let { onEvent(it) }
                }
            }
        } finally {
            closer.cancel()
            conn.disconnect()
        }
    }

    suspend fun flashlight(on: Boolean) = action("/api/flashlight", """{"on":$on}""")
    suspend fun siren(on: Boolean) = action(if (on) "/api/siren" else "/api/siren/stop", "")
    suspend fun flipCamera() = action("/api/camera/flip", "")
    suspend fun restartCamera() = action("/api/camera/restart", "")
    suspend fun setRecording(on: Boolean) = action("/api/recording", """{"on":$on}""")
    suspend fun setZoom(zoom: Float) = action("/api/camera", """{"zoom":$zoom}""")
    suspend fun setExposure(steps: Int) = action("/api/camera", """{"exposure":$steps}""")
    suspend fun focusAt(x: Float, y: Float) = action("/api/camera", """{"focus":{"x":$x,"y":$y}}""")
    private suspend fun action(path: String, body: String) { request(currentHost(), "POST", path, body) }

    /** Sends a WebRTC offer; returns the answer and the path that ends the session. */
    suspend fun openLive(offer: String): Pair<String, String?> = withContext(Dispatchers.IO) {
        val conn = open(currentHost(), "POST", "/api/whep")
        try {
            conn.setRequestProperty("Content-Type", "application/sdp")
            conn.doOutput = true
            conn.outputStream.use { it.write(offer.toByteArray()) }
            val answer = read(conn)
            answer to conn.getHeaderField("Location")?.takeIf { it.startsWith("/api/whep/") }
        } finally {
            conn.disconnect()
        }
    }

    suspend fun closeLive(path: String) { request(currentHost(), "DELETE", path) }

    suspend fun snapshot(eventId: Long): ByteArray = bytes("/api/events/$eventId/snapshot")
    suspend fun visitorMessage(eventId: Long): ByteArray = bytes("/api/events/$eventId/audio")
    suspend fun messageAudio(id: String): ByteArray = bytes("/api/messages/$id/audio")

    private suspend fun bytes(path: String): ByteArray = withContext(Dispatchers.IO) {
        val conn = open(currentHost(), "GET", path)
        try {
            failOnError(conn)
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadClip(clipId: Long, out: OutputStream) = withContext(Dispatchers.IO) {
        val conn = open(currentHost(), "GET", "/api/clips/$clipId/video")
        try {
            failOnError(conn)
            val expected = conn.contentLengthLong
            var copied = 0L
            conn.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    copied += n
                }
            }
            if (expected in 0..Long.MAX_VALUE && copied != expected) throw IOException("The download stopped early")
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun request(host: String, method: String, path: String, body: String? = null): String =
        withContext(Dispatchers.IO) {
            val conn = open(host, method, path)
            try {
                if (body != null) {
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                read(conn)
            } finally {
                conn.disconnect()
            }
        }

    private fun open(host: String, method: String, path: String): HttpURLConnection {
        val token = token
        refusals[host]?.let { r ->
            if (r.token == token && System.nanoTime() - r.untilNs < 0) throw CameraHttpException(401, "The camera has a new code")
        }
        return (URL(address(host, path)).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = false // a redirect must never carry the token elsewhere
            useCaches = false
            setRequestProperty("Authorization", "Bearer $token")
        }
    }

    private fun read(conn: HttpURLConnection): String {
        failOnError(conn)
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun failOnError(conn: HttpURLConnection) {
        val status = conn.responseCode
        val host = conn.url.host
        if (status in 200..299) {
            refusals.remove(host)
            return
        }
        val refused = status == 401 || (status == 429 && refusals[host]?.token == token)
        if (refused) {
            refusals[host] = Refusal(token, System.nanoTime() + REFUSED_WAIT_NS)
            throw CameraHttpException(401, "The camera has a new code")
        }
        val message = conn.errorStream?.bufferedReader()?.use { it.readText() }
            ?.let(MiniJson::parseObject)?.get("error") as? String
        throw CameraHttpException(status, message ?: "The camera answered with error $status")
    }

    private companion object {
        const val READ_TIMEOUT_MS = 8_000
        /** The camera sends something at least every 50 s. */
        const val STREAM_SILENCE_MS = 120_000
        const val REFUSED_WAIT_NS = 60_000_000_000L
        const val PAGE_SIZE = 500
        const val MAX_PAGES = 12
    }
}

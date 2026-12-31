package com.perch.cam.viewer

import android.graphics.Bitmap
import com.perch.cam.away.AwayKeys
import com.perch.cam.away.AwayRoute
import com.perch.cam.control.FamilyCode
import com.perch.cam.control.RemoteSettings
import com.perch.cam.util.MiniJson
import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSink
import org.webrtc.PeerConnection
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

internal typealias CleanupNetwork = () -> Pair<SocketFactory, Dns>?

/** The camera answered, but not with success. */
class CameraHttpException(val status: Int) : IOException(cameraStatusMessage(status))

private fun cameraStatusMessage(status: Int): String = when (status) {
    400 -> "The camera rejected the request. Check your input and try again."
    401 -> "Scan the camera code again."
    403 -> "This code does not allow that. Ask the camera owner for access."
    404, 405 -> "This item or feature is unavailable. Check the camera and its app version."
    409 -> "Check that the camera is ready and supports this action."
    413 -> "The request is too large. Try a shorter message."
    429 -> "Too many requests. Wait a minute and try again."
    in 500..599 -> "Camera error. Check the camera before trying again."
    else -> "Check the camera and try again."
}

private const val MAX_VOICE_BYTES = 1024L * 1024
internal const val MAX_SNAPSHOT_BYTES = 2L * 1024 * 1024
private val snapshotPermits = Semaphore(2)

private class CameraSnapshotSlot {
    val permit = Semaphore(1)
    var users = 0
}

private val snapshotSlots = mutableMapOf<String, CameraSnapshotSlot>()

private suspend fun <T> withCameraSnapshotSlot(cameraId: String, action: suspend () -> T): T {
    // Count waiters too, so a new client cannot bypass an existing queue for this camera.
    val slot = synchronized(snapshotSlots) {
        snapshotSlots.getOrPut(cameraId) { CameraSnapshotSlot() }.also { it.users++ }
    }
    try {
        return slot.permit.withPermit { action() }
    } finally {
        synchronized(snapshotSlots) {
            slot.users--
            if (slot.users == 0) snapshotSlots.remove(cameraId)
        }
    }
}

internal fun readVoiceResponse(body: ResponseBody): ByteArray =
    readBoundedResponse(body, MAX_VOICE_BYTES, "voice")

internal fun readSnapshotResponse(body: ResponseBody): ByteArray =
    readBoundedResponse(body, MAX_SNAPSHOT_BYTES, "snapshot")

internal fun readMetadataResponse(body: ResponseBody, path: String): String {
    val limit = when (path.substringBefore('?')) {
        "/api/hello" -> 1_000L
        "/api/status" -> 128L * 1024
        "/api/recordings", "/api/events" -> 2L * 1024 * 1024
        "/api/settings", "/api/family", "/api/messages" -> 256L * 1024
        else -> error("Unknown metadata endpoint")
    }
    val bytes = readBoundedResponse(body, limit, "metadata")
    return try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        throw IOException("Unreadable answer")
    }
}

private fun readBoundedResponse(body: ResponseBody, maxBytes: Long, kind: String): ByteArray {
    val expected = body.contentLength()
    if (expected == 0L || expected > maxBytes) throw IOException("Invalid $kind response size")

    val source = body.source()
    val limit = if (expected < 0) maxBytes else expected
    // Probe one byte past the limit so an exact fit succeeds only at EOF.
    if (source.request(limit + 1)) throw IOException("${kind.replaceFirstChar { it.uppercaseChar() }} response too large")
    val size = source.buffer.size
    if (size == 0L || (expected >= 0 && size != expected)) throw IOException("Incomplete $kind response")
    return source.readByteArray(size)
}

internal fun viewerErrorMessage(error: Exception): String = when (error) {
    is CancellationException -> throw error
    is CameraHttpException -> cameraStatusMessage(error.status)
    is IOException -> "Check the camera and your connection before trying again."
    else -> "Check the camera before trying again."
}

/**
 * Talks to one paired camera. It can have several addresses (home Wi-Fi, Tailscale), so the first
 * one that answers as the right camera is used until it stops working. When none does, [away] finds
 * it from another network.
 */
class CameraClient internal constructor(
    private val connectTimeoutMs: Int = 3_000,
    private val away: AwayRoute? = null,
    private val cleanupNetwork: CleanupNetwork = { null },
    camera: () -> PairedCamera?
) {
    // Links resolve to null as soon as their pairing expires, even before the UI catches up.
    private val resolve = camera
    private fun camera() = resolve() ?: throw CancellationException("Camera pairing changed")

    private class Refusal(val token: String, val untilNs: Long)

    /** One of the camera's addresses, or [AWAY]. */
    @Volatile
    private var host: String? = null

    /**
     * Addresses that refused our code. The camera blocks an address after 5 wrong codes in a
     * minute, so nothing here asks again until the wait is over or the camera is scanned again.
     */
    private val refusals = ConcurrentHashMap<String, Refusal>()

    // Synchronous UI reads deny owner privileges during disposal. Requests require camera().
    internal val token: String? get() = resolve()?.token
    internal val isFamily: Boolean get() = token?.let { FamilyCode.selector(it).isNotEmpty() } ?: true

    /** Rediscover the camera on the new network without forgetting refused codes. */
    private var alertGeneration: Long? = null

    internal fun prepareAlertRoute(networks: AlertNetwork<*>): Long {
        val expected = networks.generation
        if (alertGeneration != expected) host = null
        alertGeneration = expected
        return expected
    }

    private val streams by lazy {
        OkHttpClient.Builder()
            .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(STREAM_SILENCE_MS.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val localReads by lazy {
        streams.newBuilder().readTimeout(READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS).build()
    }

    private val awayReads by lazy {
        streams.newBuilder().readTimeout(AWAY_READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS).build()
    }

    private fun reads(host: String) = if (host == AWAY) awayReads else localReads

    // Bound the whole call even when bytes arrive often enough to reset the read timeout.
    private val localMetadata by lazy { localReads.newBuilder().callTimeout(12, TimeUnit.SECONDS).build() }
    private val awayMetadata by lazy { awayReads.newBuilder().callTimeout(25, TimeUnit.SECONDS).build() }

    private fun metadataClient(host: String) = if (host == AWAY) awayMetadata else localMetadata

    /** Null until an address has answered. */
    fun url(path: String): String? {
        val target = host ?: return null
        return runCatching {
            val url = address(target, path)
            camera()
            url
        }.getOrNull()
    }

    internal class Playback(val url: String, val headers: Map<String, String>)

    internal val playbackRefused: Boolean
        get() {
            val target = host ?: return false
            return refused(target, token ?: return false)
        }

    /** Resolve both parts together. A tunnel lookup can overlap a pairing change. */
    internal fun playback(clipId: Long): Playback? {
        val target = host ?: return null
        return runCatching {
            val url = address(target, "/api/clips/$clipId/video")
            Playback(url, mapOf("Authorization" to authorization(target)))
        }.getOrNull()
    }

    private fun address(host: String, path: String): String {
        if (host != AWAY) return "http://$host:${camera().port}$path"
        val port = away?.port(camera()) ?: throw IOException("The tunnel is closed")
        return "http://127.0.0.1:$port$path"
    }

    /** Null while the camera is on this network; otherwise what live video needs to get across. */
    fun awayServers(): List<PeerConnection.IceServer>? {
        if (host != AWAY) return null
        val current = resolve() ?: return null
        return away?.iceServers(current).orEmpty()
    }

    private class StatusResponse(val status: CameraStatus, val timestamp: Long?)

    suspend fun status(): CameraStatus = statusResponse().status.also { camera() }

    private suspend fun statusResponse(): StatusResponse {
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

    private suspend fun statusFrom(host: String): StatusResponse {
        val m = MiniJson.parseObject(readMetadata(host, "/api/status")) ?: throw IOException("Unreadable answer")
        val status = CameraStatus.from(m, family = isFamily) ?: throw IOException("Unreadable answer")
        // After a router hands out addresses again, another camera can sit on this one's address.
        if (status.cameraId != camera().id) throw IOException("A different camera answered")
        return StatusResponse(status, (m["timestamp"] as? Long)?.takeIf { it > 0L })
    }

    private suspend fun findHost(): StatusResponse = coroutineScope {
        val initial = camera()
        val service = initial.service
        val hosts = initial.hosts + listOfNotNull(AWAY.takeIf { away != null && service != null })
        val results = Channel<Pair<String, Result<StatusResponse>>>(hosts.size)
        hosts.forEach { h ->
            async {
                val r = try {
                    if (h == AWAY) {
                        // At home the direct way answers first, and nothing leaves the house.
                        if (hosts.size > 1) delay(HOME_FIRST_MS)
                        away!!.connect(camera())
                    } else if (service != null || h != "127.0.0.1") {
                        // Saved addresses can outlive the service. Only literal loopback stays on this phone.
                        prove(h)
                    }
                    Result.success(statusFrom(h))
                } catch (e: Exception) {
                    // A stale provider can throw cancellation in an otherwise active child.
                    // Report that result too, or the parent will wait for it forever.
                    ensureActive()
                    Result.failure(e)
                }
                results.send(h to r)
            }
        }
        var problem: Throwable? = null
        repeat(hosts.size) {
            val (h, result) = results.receive()
            camera()
            result.onSuccess { status ->
                host = h
                coroutineContext.cancelChildren()
                return@coroutineScope status
            }.onFailure { if (it is CameraHttpException || problem !is CameraHttpException) problem = it }
        }
        throw problem ?: IOException("No address to try")
    }

    /**
     * The saved addresses mean something else on another network, where any device can sit on them.
     * So the camera shows that it knows the code before it is sent there.
     */
    private suspend fun prove(host: String) = withContext(Dispatchers.IO) {
        val expected = camera()
        val challenge = AwayKeys.newChallenge()
        val path = helloPath(expected, challenge)
        val request = getBuilder(host, path).build()
        val answer = executeCancellable(metadataClient(host), request) { result ->
            if (result.code == 200) result.body?.let { readMetadataResponse(it, path) }.orEmpty() else ""
        }
        verifyHello(expected, challenge, answer)
    }

    private fun helloPath(expected: PairedCamera, challenge: String) =
        "/api/hello?challenge=$challenge${FamilyCode.selector(expected.token)}"

    private fun verifyHello(expected: PairedCamera, challenge: String, answer: String) {
        val m = MiniJson.parseObjectStrict(answer)
        val proof = m?.get("proof") as? String
        // Another camera of the same owner can have this address now.
        if (proof == null || m["cameraId"] != expected.id) throw IOException("Not this camera")
        if (!AwayKeys(expected.token).isProof(proof, challenge)) throw CameraHttpException(401)
    }

    private suspend fun currentHost(): String {
        val current = camera()
        host?.takeIf { it != AWAY || away?.port(current) != null }?.let { return it }
        status()
        return host ?: throw IOException("Camera not reachable")
    }

    suspend fun recordings(before: Long? = null): RecordingPage {
        require(before == null || before > 0)
        val cameraId = camera().id
        val path = "/api/recordings?limit=${RecordingPage.LIMIT}" + (before?.let { "&before=$it" } ?: "")
        val body = readMetadata(currentHost(), path)
        return RecordingPage.parse(cameraId, body, before)
    }

    /** Everything in the time range, newest first, however many there are. */
    suspend fun events(from: Long, to: Long): List<CameraEvent> {
        val id = camera().id
        val all = LinkedHashMap<Long, CameraEvent>()
        var end = to
        for (page in 1..MAX_PAGES) {
            val body = readMetadata(currentHost(), "/api/events?limit=$PAGE_SIZE&from=$from&to=$end")
            val rows = MiniJson.parseObject("{\"events\":$body}")?.get("events") as? List<*> ?: throw IOException("Unreadable answer")
            @Suppress("UNCHECKED_CAST")
            val events = rows.mapNotNull { (it as? Map<String, Any?>)?.let { m -> CameraEvent.from(id, m) } }
            events.forEach { all[it.id] = it }
            val oldest = events.minOfOrNull { it.timestamp }
            if (rows.size < PAGE_SIZE || oldest == null || oldest + 1 >= end) break
            end = oldest + 1 // the same millisecond can hold more than one event
        }
        val family = isFamily
        return all.values.map { it.forViewer(family) }
    }

    data class Grant(val id: String, val name: String, val clips: Boolean)
    data class Family(val codes: List<Grant>, val history: List<String>)

    suspend fun family(): Family {
        val map = MiniJson.parseObject(readMetadata(currentHost(), "/api/family")) ?: throw IOException("Invalid family data")
        val grants = (map["codes"] as? List<*>).orEmpty().mapNotNull { item ->
            val row = item as? Map<*, *> ?: return@mapNotNull null
            val id = row["id"] as? String ?: return@mapNotNull null
            if (!id.matches(Regex("g[a-f0-9]{16}"))) return@mapNotNull null
            Grant(id, row["name"] as? String ?: return@mapNotNull null, row["clips"] == true)
        }
        return Family(grants, (map["history"] as? List<*>).orEmpty().filterIsInstance<String>().take(50))
    }

    suspend fun revoke(id: String) {
        require(id.matches(Regex("g[a-f0-9]{16}")))
        request(currentHost(), "DELETE", "/api/family/$id")
    }

    suspend fun settings(): RemoteSettings = parseSettings(readMetadata(currentHost(), "/api/settings"))

    /** [change] comes from [RemoteSettings.difference]. */
    suspend fun changeSettings(change: Map<String, Any?>): RemoteSettings =
        parseSettings(request(currentHost(), "POST", "/api/settings", MiniJson.stringify(change)))

    private fun parseSettings(json: String) =
        MiniJson.parseObject(json)?.let(RemoteSettings::fromJson) ?: throw IOException("Unreadable answer")

    suspend fun messages(): List<SavedMessage> =
        rows(readMetadata(currentHost(), "/api/messages")).mapNotNull(SavedMessage::fromMap)

    suspend fun addTextMessage(text: String) {
        addMessage(MiniJson.stringify(mapOf("text" to text)))
    }

    suspend fun addVoiceMessage(name: String, audio: ByteArray, seconds: Int) {
        val body = mapOf("name" to name, "seconds" to seconds, "audio" to java.util.Base64.getEncoder().encodeToString(audio))
        addMessage(MiniJson.stringify(body))
    }

    private suspend fun addMessage(json: String) {
        val host = currentHost()
        val auth = authorization(host)
        val bytes = json.toByteArray(Charsets.UTF_8)
        val body = object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            // A 503 with Retry-After: 0 can trigger a follow-up even with connection retries off.
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes)
            }
        }
        val request = getBuilder(host, "/api/messages").header("Authorization", auth).post(body).build()
        executeCancellable(reads(host), request) { result ->
            failOnError(result, host)
            if (result.code != 201) throw IOException("Message creation was not confirmed")
        }
    }

    suspend fun removeMessage(id: String) { request(currentHost(), "DELETE", "/api/messages/$id") }
    suspend fun playMessage(id: String) = action("/api/messages/$id/play", "")
    suspend fun say(text: String) = action("/api/say", MiniJson.stringify(mapOf("text" to text)))

    private fun rows(json: String): List<Map<*, *>> =
        (MiniJson.parseObject("{\"rows\":$json}")?.get("rows") as? List<*>)?.filterIsInstance<Map<*, *>>()
            ?: throw IOException("Unreadable answer")

    /**
     * Waits for new events and hands over each one. Returns or throws when the connection ends.
     * [onOpen] starts catch-up on headers. [onHealthy] runs once, after the first
     * heartbeat or successfully handled event. Headers alone can precede immediate EOF.
     */
    suspend fun watchEvents(
        onOpen: suspend (Long) -> Unit,
        onEvent: suspend (CameraEvent) -> Unit,
        onHealthy: suspend () -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val response = statusResponse()
        if (response.status.access == "live") throw CameraHttpException(403)
        val target = currentHost()
        val request = Request.Builder()
            .url(address(target, "/api/events/stream"))
            .header("Authorization", authorization(target))
            .header("Accept-Encoding", "identity")
            .build()
        val call = streams.newCall(request)
        try {
            executeCancellable(call) { result ->
                failOnError(result, target)
                if (result.headers.values("Content-Encoding").any { !it.equals("identity", true) }) {
                    throw IOException()
                }
                onOpen(response.timestamp ?: System.currentTimeMillis())
                val reader = EventLineReader(result.body?.source() ?: throw IOException(), call::cancel)
                var healthy = false
                var ignoredLines = 0
                while (true) {
                    ensureActive()
                    val line = reader.readLine() ?: break
                    ensureActive()
                    if (line != ":") {
                        val event = if (line.startsWith("data: ")) {
                            MiniJson.parseObject(line.removePrefix("data: "))?.let { CameraEvent.from(camera().id, it) }
                        } else null
                        // Junk lines can keep the per-line read deadline from expiring forever.
                        if (event == null) {
                            if (++ignoredLines > 4) throw IOException()
                            continue
                        }
                        onEvent(event.forViewer(isFamily))
                    }
                    ignoredLines = 0
                    if (!healthy) {
                        ensureActive()
                        onHealthy()
                        healthy = true
                    }
                }
            }
        } catch (e: CameraHttpException) {
            throw e
        } catch (_: IOException) {
            ensureActive()
            throw IOException("Cannot read event stream")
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

    // Only the exact session we opened can be closed after retirement. Never rediscover a host
    // or look up credentials for cleanup. Keep the authorization out of generated toString().
    class LiveSession internal constructor(
        internal val endpoint: URL, internal val camera: PairedCamera, internal val viaTunnel: Boolean
    )

    suspend fun openLive(offer: String, fromAway: Boolean = false): Pair<String, LiveSession?> {
        var session: LiveSession? = null
        try {
            val answer = withContext(Dispatchers.IO) {
                val target = currentHost()
                val expected = camera()
                val auth = authorization(target, expected.token)
                val conn = open(target, "POST", "/api/whep", auth)
                try {
                    conn.setRequestProperty("Content-Type", "application/sdp")
                    if (fromAway) conn.setRequestProperty("X-Perch-Away", "1")
                    conn.doOutput = true
                    conn.outputStream.use { it.write(offer.toByteArray()) }
                    failOnError(conn.responseCode, target)
                    conn.getHeaderField("Location")?.takeIf(LIVE_PATH::matches)?.let { path ->
                        session = LiveSession(URL(conn.url, path), expected, target == AWAY)
                    }
                    conn.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    conn.disconnect()
                }
            }
            camera()
            return answer to session
        } catch (e: Throwable) {
            // Cancellation on the way back from IO can discard the answer before the caller owns it.
            session?.let { withContext(NonCancellable) { runCatching { closeLive(it) } } }
            throw e
        }
    }

    internal suspend fun closeLive(session: LiveSession): Unit = withContext(Dispatchers.IO) {
        val endpoint = session.endpoint
        val expected = session.camera
        val direct = !session.viaTunnel && endpoint.host != "127.0.0.1" && !endpoint.host.equals("localhost", true)
        val builder = streams.newBuilder().proxy(Proxy.NO_PROXY)
        if (direct) {
            // Two Wi-Fi networks can have identical IPs. Bind both connections and DNS to one network.
            val (sockets, dns) = runCatching { cleanupNetwork() }.getOrNull() ?: return@withContext
            builder.socketFactory(sockets).dns(dns).connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        }
        // The server closes the hello socket. Refuse a changed peer on the next connection.
        var provedRoute: Pair<InetAddress, InetAddress>? = null
        val cleanup = builder
            .callTimeout(1, TimeUnit.SECONDS).connectTimeout(1, TimeUnit.SECONDS).readTimeout(1, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val socket = chain.connection()?.socket() ?: throw IOException("No camera connection")
                if (direct) {
                    val route = socket.localAddress to socket.inetAddress
                    if (request.method == "GET") provedRoute = route
                    else {
                        if (route != provedRoute) throw IOException("Camera route changed")
                        provedRoute = null
                    }
                } else if (!socket.inetAddress.isLoopbackAddress) throw IOException("Expected loopback")
                chain.proceed(request)
            }.build()
        try {
            if (session.viaTunnel) {
                // A closed tunnel's loopback port may have been reused.
                if (away?.port(expected) != endpoint.port) return@withContext
            } else if (direct) {
                // Even a home-only address may now belong to a different device.
                val challenge = AwayKeys.newChallenge()
                val path = helloPath(expected, challenge)
                val hello = Request.Builder().url(URL(endpoint, path)).build()
                cleanup.newCall(hello).execute().use { response ->
                    if (response.code != 200) return@withContext
                    val body = response.body ?: return@withContext
                    verifyHello(expected, challenge, readMetadataResponse(body, path))
                }
            }
            ensureActive()
            val delete = Request.Builder().url(endpoint).delete()
                .header("Authorization", "Bearer ${expected.token}").build()
            cleanup.newCall(delete).execute().close()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort only. Never retry cleanup through a new pairing or address.
        }
    }

    suspend fun snapshot(eventId: Long): ByteArray =
        readGet(currentHost(), "/api/events/$eventId/snapshot", ::readSnapshotResponse)

    suspend fun snapshotBitmap(eventId: Long, maxEdge: Int): Bitmap? = withContext(Dispatchers.Default) {
        if (maxEdge <= 0) return@withContext null
        withCameraSnapshotSlot(camera().id) {
            snapshotPermits.withPermit {
                withTimeoutOrNull(6_000L) {
                    ensureActive()
                    val jpeg = snapshot(eventId)
                    ensureActive()
                    val bitmap = SnapshotDecoder.decode(jpeg, maxEdge)
                    ensureActive()
                    camera()
                    bitmap
                }
            }
        }
    }

    suspend fun visitorMessage(eventId: Long): ByteArray =
        readGet(currentHost(), "/api/events/$eventId/audio", ::readVoiceResponse)

    suspend fun messageAudio(id: String): ByteArray =
        readGet(currentHost(), "/api/messages/$id/audio", ::readVoiceResponse)

    suspend fun downloadClip(clipId: Long, out: OutputStream) = withContext(Dispatchers.IO) {
        val target = currentHost()
        val conn = open(target, "GET", "/api/clips/$clipId/video")
        try {
            failOnError(conn.responseCode, target)
            val expected = conn.contentLengthLong
            var copied = 0L
            conn.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    camera()
                    val n = input.read(buffer)
                    if (n < 0) break
                    camera()
                    out.write(buffer, 0, n)
                    copied += n
                }
            }
            camera()
            if (expected in 0..Long.MAX_VALUE && copied != expected) throw IOException("The download stopped early")
        } finally {
            conn.disconnect()
        }
    }

    private fun getBuilder(host: String, path: String): Request.Builder = try {
        Request.Builder().url(address(host, path))
    } catch (e: IllegalArgumentException) {
        throw IOException("Invalid camera address", e)
    }

    private suspend fun readMetadata(host: String, path: String): String =
        readGet(host, path, { readMetadataResponse(it, path) }, metadataClient(host))

    private suspend fun <T> readGet(
        host: String,
        path: String,
        read: (ResponseBody) -> T,
        client: OkHttpClient = reads(host)
    ): T {
        val auth = authorization(host)
        val request = getBuilder(host, path).header("Authorization", auth).build()
        return executeCancellable(client, request) { result ->
            failOnError(result, host)
            read(result.body ?: throw IOException("Unreadable answer"))
        }
    }

    private suspend fun <T> executeCancellable(
        client: OkHttpClient,
        request: Request,
        read: suspend (Response) -> T
    ): T = executeCancellable(client.newCall(request), read)

    private suspend fun <T> executeCancellable(call: Call, read: suspend (Response) -> T): T = withContext(Dispatchers.IO) {
        // Arm cancellation before execute() and keep it active through the body read.
        val closer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            camera()
            call.execute().use { result ->
                ensureActive()
                camera()
                read(result).also { camera() }
            }
        } catch (e: IOException) {
            ensureActive() // call.cancel() can surface as a socket error.
            throw e
        } finally {
            closer.cancel()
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
                failOnError(conn.responseCode, host)
                conn.inputStream.bufferedReader().use { it.readText() }.also { camera() }
            } finally {
                conn.disconnect()
            }
        }

    private fun refused(host: String, token: String) =
        refusals[host]?.let { it.token == token && System.nanoTime() - it.untilNs < 0 } == true

    private fun authorization(host: String, token: String = camera().token): String {
        if (refused(host, token)) throw CameraHttpException(401)
        return "Bearer $token"
    }

    private fun open(host: String, method: String, path: String, auth: String = authorization(host)): HttpURLConnection {
        val url = URL(address(host, path))
        camera()
        return connection(url, method, if (host == AWAY) AWAY_READ_TIMEOUT_MS else READ_TIMEOUT_MS)
            .apply { setRequestProperty("Authorization", auth) }
    }

    private fun connection(url: URL, method: String, timeout: Int) =
        (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = timeout
            instanceFollowRedirects = false // a redirect must never carry the token elsewhere
            useCaches = false
        }

    // Check the status before reading any payload. Error bodies are untrusted and can be unbounded.
    internal fun failOnError(conn: HttpURLConnection) = failOnError(conn.responseCode, conn.url.host)

    internal fun failOnError(response: Response, host: String) = failOnError(response.code, host)

    private fun failOnError(status: Int, host: String) {
        if (status in 200..299) {
            refusals.remove(host)
            return
        }
        if (status == 401 || status == 429) {
            val token = camera().token
            if (status == 429 && refusals[host]?.token != token) throw CameraHttpException(status)
            refusals[host] = Refusal(token, System.nanoTime() + REFUSED_WAIT_NS)
            throw CameraHttpException(401)
        }
        throw CameraHttpException(status)
    }

    private companion object {
        /** Stands for the tunnel in place of an address; no address looks like this. */
        const val AWAY = "(away)"
        val LIVE_PATH = Regex("/api/whep/[A-Za-z0-9_-]+")
        const val HOME_FIRST_MS = 1_200L
        const val READ_TIMEOUT_MS = 8_000
        const val AWAY_READ_TIMEOUT_MS = 15_000
        /** The camera sends something at least every 50 s. */
        const val STREAM_SILENCE_MS = 120_000
        const val REFUSED_WAIT_NS = 60_000_000_000L
        const val PAGE_SIZE = 500
        const val MAX_PAGES = 12
    }
}

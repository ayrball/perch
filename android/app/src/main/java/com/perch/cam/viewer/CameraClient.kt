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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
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
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketAddress
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

/** One snapshot of Android's default network. Never fall back to process routing. */
internal class LanNetwork(
    private val sockets: SocketFactory,
    private val dns: Dns,
    private val current: () -> Boolean
) {
    @Volatile private var expired = false

    fun isCurrent(): Boolean {
        if (!expired && !runCatching(current).getOrDefault(false)) expired = true
        return !expired
    }

    fun bind(client: OkHttpClient.Builder): OkHttpClient.Builder =
        client.socketFactory(sockets).dns(dns).connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .addNetworkInterceptor { chain ->
                if (!isCurrent()) throw IOException("Camera network changed")
                chain.proceed(chain.request())
            }
}

/** The camera answered, but not with success. */
class CameraHttpException(val status: Int) : IOException(cameraStatusMessage(status)) {
    internal val deniesAccess get() = status == 401 || status == 403
}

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
    private val lanNetwork: () -> LanNetwork? = { null },
    private val ownPhone: Boolean = false,
    camera: () -> PairedCamera?
) {
    // Links resolve to null as soon as their pairing expires, even before the UI catches up.
    private val resolve = camera
    private fun camera() = resolve() ?: throw CancellationException("Camera pairing changed")

    private class Refusal(val token: String, val untilNs: Long)

    private val cached = AtomicReference<Route?>()
    private val playbackRevision = AtomicLong()

    // One refusal retires every open owner page, even if the UI misses a short role change.
    private val refusalsSeen = MutableStateFlow(0L)
    internal val ownerRevision = refusalsSeen.asStateFlow()

    private fun cachedRoute(): Route? {
        val route = cached.get() ?: return null
        if (route.isCurrent()) return route
        cached.compareAndSet(route, null)
        return null
    }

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
        if (alertGeneration != expected) cached.set(null)
        alertGeneration = expected
        return expected
    }

    private val streams by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(STREAM_SILENCE_MS.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    private fun captureNetwork() = runCatching { lanNetwork() }.getOrNull()

    // A host string alone cannot identify the network that proved the camera's identity.
    private inner class Route(val host: String) {
        val lan = if (host == AWAY || host == "127.0.0.1") null else {
            captureNetwork() ?: throw IOException("No camera network")
        }

        fun isCurrent() = lan?.isCurrent() != false
        fun checkCurrent() {
            if (!isCurrent()) throw IOException("Camera network changed")
        }

        @Volatile var clipsAllowed = false
        @Volatile var verifiedOwner: Long? = null
        @Volatile private var peer: Pair<InetAddress, SocketAddress>? = null
        fun sameEndpoint(other: Route) = host == other.host && peer == other.peer

        val stream by lazy {
            val base = this@CameraClient.streams
            if (lan == null) base else lan.bind(base.newBuilder()).addNetworkInterceptor { chain ->
                // A name can also resolve differently between hello and the next connection.
                val socket = chain.connection()?.socket() ?: throw IOException("No camera connection")
                val remote = socket.remoteSocketAddress ?: throw IOException("No camera peer")
                val endpoints = socket.localAddress to remote
                val request = chain.request()
                if (request.header("Authorization") == null) peer = endpoints
                else if (peer != endpoints) throw IOException("Camera route changed")
                camera()
                chain.proceed(request)
            }.build()
        }
        val reads by lazy {
            val timeout = if (host == AWAY) AWAY_READ_TIMEOUT_MS else READ_TIMEOUT_MS
            stream.newBuilder().readTimeout(timeout.toLong(), TimeUnit.MILLISECONDS).build()
        }
        val metadata by lazy {
            reads.newBuilder().callTimeout(if (host == AWAY) 25L else 12L, TimeUnit.SECONDS).build()
        }
    }

    /** Null until an address has answered on the current network. */
    fun url(path: String): String? {
        val target = cachedRoute() ?: return null
        return runCatching {
            val url = address(target.host, path)
            camera()
            target.checkCurrent()
            url
        }.getOrNull()
    }

    internal class Playback(
        val url: String,
        val headers: Map<String, String>,
        val current: () -> Boolean = { true },
        private val relay: ClipRequest? = null
    ) {
        suspend fun withSource(play: suspend (String, Map<String, String>) -> Unit) {
            if (relay == null) play(url, headers)
            else withClipRelay(relay) { local -> play(local, emptyMap()) }
        }
    }

    internal val playbackRefused: Boolean
        get() {
            val target = cachedRoute() ?: return false
            return refused(target.host, token ?: return false)
        }

    internal fun playback(clipId: Long): Playback? {
        val target = cachedRoute() ?: return null
        return runCatching {
            val revision = playbackRevision.get()
            val expected = camera()
            val path = "/api/clips/$clipId/video"
            val url = address(target.host, path)

            // A lost status poll clears discovery's cache while a healthy clip keeps playing.
            // Check the original network even when rediscovery returns an identical URL.
            fun current(): Boolean {
                if (!target.clipsAllowed || refused(target.host, expected.token)) return false
                val latest = cached.get()
                if (latest != null && (!latest.clipsAllowed || !target.sameEndpoint(latest))) return false
                if (target.host == AWAY && runCatching { address(AWAY, path) }.getOrNull() != url) return false
                val paired = resolve() ?: return false
                return paired.id == expected.id && paired.token == expected.token && paired.service == expected.service &&
                    (target.host == AWAY || paired.port == expected.port) &&
                    playbackRevision.get() == revision && target.isCurrent()
            }
            if (!current()) return null
            if (target.lan == null) Playback(url, mapOf("Authorization" to authorization(target)), ::current)
            else Playback(url, emptyMap(), ::current) { range, send ->
                // Continuity applies to bytes already in flight. A seek needs a verified route.
                if (!current()) throw IOException("Clip route changed")
                val route = currentRoute()
                if (!target.sameEndpoint(route) || !current()) throw IOException("Clip route changed")
                val request = getBuilder(route, path).header("Authorization", authorization(route))
                    .header("Accept-Encoding", "identity")
                if (range != null) request.header("Range", range)
                executeCancellable(route.reads, request.build()) { response ->
                    if (!current()) throw IOException("Clip route changed")
                    failOnError(response, route.host)
                    send(response)
                }
            }
        }.getOrNull()
    }

    private fun address(host: String, path: String): String {
        if (host != AWAY) return "http://$host:${camera().port}$path"
        val port = away?.port(camera()) ?: throw IOException("The tunnel is closed")
        return "http://127.0.0.1:$port$path"
    }

    /** Null while the camera is on this network; otherwise what live video needs to get across. */
    fun awayServers(): List<PeerConnection.IceServer>? {
        if (cached.get()?.host != AWAY) return null
        val current = resolve() ?: return null
        return away?.iceServers(current).orEmpty()
    }

    private class StatusResponse(val route: Route, val status: CameraStatus, val timestamp: Long?)

    suspend fun status(): CameraStatus = statusResponse().status.also { camera() }

    internal suspend fun linkStatus(): LinkState.Online {
        // A poll already in flight cannot verify access after a concurrent refusal.
        val revision = ownerRevision.value
        val response = statusResponse()
        camera()
        // Publish the route that answered this poll, even if the status fields are unchanged.
        return LinkState.Online(
            response.status, if (response.status.access == "owner") revision else 0,
            remote = response.route.host == AWAY
        )
    }

    private suspend fun statusResponse(): StatusResponse = try {
        refreshStatus().also {
            // A later successful poll must not revive a player that lost clip access.
            if (!it.route.clipsAllowed) playbackRevision.incrementAndGet()
            if (it.status.access != "owner") refusalsSeen.update { revision -> revision + 1 }
        }
    } catch (e: CameraHttpException) {
        // A failed hello can revoke access while the status cache is empty.
        if (e.deniesAccess) {
            playbackRevision.incrementAndGet()
            refusalsSeen.update { it + 1 }
        }
        throw e
    }

    private suspend fun refreshStatus(): StatusResponse {
        cachedRoute()?.let { current ->
            try {
                return statusFrom(current)
            } catch (e: CameraHttpException) {
                throw e // reached it: another address would say the same
            } catch (e: IOException) {
                cached.compareAndSet(current, null)
            }
        }
        return findHost().also { it.route.checkCurrent() }
    }

    private suspend fun statusFrom(route: Route): StatusResponse {
        val revision = ownerRevision.value
        val m = MiniJson.parseObject(readMetadata(route, "/api/status")) ?: throw IOException("Unreadable answer")
        val status = CameraStatus.from(m, family = isFamily) ?: throw IOException("Unreadable answer")
        // After a router hands out addresses again, another camera can sit on this one's address.
        if (status.cameraId != camera().id) {
            route.clipsAllowed = false
            route.verifiedOwner = null
            throw IOException("A different camera answered")
        }
        route.checkCurrent()
        route.clipsAllowed = status.access != "live"
        route.verifiedOwner = revision.takeIf { status.access == "owner" }
        return StatusResponse(route, status, (m["timestamp"] as? Long)?.takeIf { it > 0L })
    }

    private suspend fun findHost(): StatusResponse = coroutineScope {
        val initial = camera()
        val service = initial.service
        val hosts = initial.hosts + listOfNotNull(AWAY.takeIf { away != null && service != null })
        val results = Channel<Result<StatusResponse>>(hosts.size)
        hosts.forEach { h ->
            async {
                val r = try {
                    val route = Route(h)
                    if (h == AWAY) {
                        // At home the direct way answers first, and nothing leaves the house.
                        if (hosts.size > 1) delay(HOME_FIRST_MS)
                        away!!.connect(camera())
                    } else if (service != null || h != "127.0.0.1") {
                        // Saved addresses can outlive the service. Only literal loopback stays on this phone.
                        prove(route)
                    }
                    Result.success(statusFrom(route))
                } catch (e: Exception) {
                    // A stale provider can throw cancellation in an otherwise active child.
                    // Report that result too, or the parent will wait for it forever.
                    ensureActive()
                    Result.failure(e)
                }
                results.send(r)
            }
        }
        var problem: Throwable? = null
        repeat(hosts.size) {
            val result = results.receive()
            camera()
            result.onSuccess { status ->
                if (!status.route.isCurrent()) {
                    if (problem !is CameraHttpException) problem = IOException("Camera network changed")
                    return@repeat
                }
                cached.set(status.route)
                coroutineContext.cancelChildren()
                return@coroutineScope status
            }.onFailure { failure ->
                val denied = (problem as? CameraHttpException)?.deniesAccess == true
                if (!denied && (failure is CameraHttpException || problem !is CameraHttpException)) problem = failure
            }
        }
        throw problem ?: IOException("No address to try")
    }

    /**
     * The saved addresses mean something else on another network, where any device can sit on them.
     * So the camera shows that it knows the code before it is sent there.
     */
    private suspend fun prove(route: Route) = withContext(Dispatchers.IO) {
        val expected = camera()
        val challenge = AwayKeys.newChallenge()
        val path = helloPath(expected, challenge)
        val request = getBuilder(route, path).build()
        val answer = executeCancellable(route.metadata, request) { result ->
            if (result.code == 200) result.body?.let { readMetadataResponse(it, path) }.orEmpty() else ""
        }
        route.checkCurrent()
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

    private suspend fun currentRoute(): Route {
        val current = camera()
        cachedRoute()?.takeIf { it.host != AWAY || away?.port(current) != null }?.let { return it }
        status()
        return cachedRoute() ?: throw IOException("Camera not reachable")
    }

    // Rediscovery can itself report a downgrade while an owner action is waiting for a route.
    private suspend fun ownerRoute(): Route {
        if (ownPhone) return currentRoute()
        val revision = ownerRevision.value
        val route = currentRoute()
        if (route.verifiedOwner != revision || isFamily || revision != ownerRevision.value) throw CameraHttpException(403)
        return route
    }

    suspend fun recordings(before: Long? = null): RecordingPage {
        require(before == null || before > 0)
        val cameraId = camera().id
        val path = "/api/recordings?limit=${RecordingPage.LIMIT}" + (before?.let { "&before=$it" } ?: "")
        val body = readMetadata(ownerRoute(), path)
        return RecordingPage.parse(cameraId, body, before)
    }

    /** Everything in the time range, newest first, however many there are. */
    suspend fun events(from: Long, to: Long): List<CameraEvent> {
        val id = camera().id
        val all = LinkedHashMap<Long, CameraEvent>()
        var end = to
        for (page in 1..MAX_PAGES) {
            val body = readMetadata(currentRoute(), "/api/events?limit=$PAGE_SIZE&from=$from&to=$end")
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
        val map = MiniJson.parseObject(readMetadata(ownerRoute(), "/api/family")) ?: throw IOException("Invalid family data")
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
        request(ownerRoute(), "DELETE", "/api/family/$id")
    }

    suspend fun settings(): RemoteSettings = parseSettings(readMetadata(ownerRoute(), "/api/settings"))

    /** [change] comes from [RemoteSettings.difference]. */
    suspend fun changeSettings(change: Map<String, Any?>): RemoteSettings =
        parseSettings(request(ownerRoute(), "POST", "/api/settings", MiniJson.stringify(change)))

    private fun parseSettings(json: String) =
        MiniJson.parseObject(json)?.let(RemoteSettings::fromJson) ?: throw IOException("Unreadable answer")

    suspend fun messages(): List<SavedMessage> =
        rows(readMetadata(ownerRoute(), "/api/messages")).mapNotNull(SavedMessage::fromMap)

    suspend fun addTextMessage(text: String) {
        addMessage(MiniJson.stringify(mapOf("text" to text)))
    }

    suspend fun addVoiceMessage(name: String, audio: ByteArray, seconds: Int) {
        val body = mapOf("name" to name, "seconds" to seconds, "audio" to java.util.Base64.getEncoder().encodeToString(audio))
        addMessage(MiniJson.stringify(body))
    }

    private fun oneShot(text: String, type: String) = object : RequestBody() {
        private val bytes = text.toByteArray(Charsets.UTF_8)
        override fun contentType() = type.toMediaType()
        override fun contentLength() = bytes.size.toLong()
        // A 503 with Retry-After: 0 can trigger a follow-up even with connection retries off.
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    private suspend fun addMessage(json: String) {
        val route = currentRoute()
        val request = getBuilder(route, "/api/messages").header("Authorization", authorization(route))
            .post(oneShot(json, "application/json")).build()
        executeCancellable(route.reads, request) { result ->
            failOnError(result, route.host)
            if (result.code != 201) throw IOException("Message creation was not confirmed")
        }
    }

    suspend fun removeMessage(id: String) { request(currentRoute(), "DELETE", "/api/messages/$id") }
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
        val target = response.route
        val request = getBuilder(target, "/api/events/stream")
            .header("Authorization", authorization(target))
            .header("Accept-Encoding", "identity")
            .build()
        val call = target.stream.newCall(request)
        try {
            executeCancellable(call) { result ->
                target.checkCurrent()
                failOnError(result, target.host)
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
                    target.checkCurrent()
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
    private suspend fun action(path: String, body: String) { request(currentRoute(), "POST", path, body) }

    // Only the exact session we opened can be closed after retirement. Never rediscover a host
    // or look up credentials for cleanup. Keep the authorization out of generated toString().
    class LiveSession internal constructor(
        internal val endpoint: URL, internal val camera: PairedCamera, internal val viaTunnel: Boolean
    )

    /** The connection candidates and the offer must use the same verified route. */
    internal class LiveRoute(
        val awayServers: List<PeerConnection.IceServer>?,
        private val send: suspend (String) -> Pair<String, LiveSession?>
    ) {
        suspend fun openLive(offer: String) = send(offer)
    }

    internal suspend fun prepareLive(): LiveRoute = withContext(Dispatchers.IO) {
        // A first live or talk attempt can precede the link's first status poll.
        val target = currentRoute()
        val expected = camera()
        val endpoint = getBuilder(target, "/api/whep").build().url
        val servers = if (target.host == AWAY) away?.iceServers(expected).orEmpty() else null
        camera()
        target.checkCurrent()
        LiveRoute(servers) { offer -> openLive(target, endpoint, expected, offer) }
    }

    private suspend fun openLive(
        target: Route, endpoint: HttpUrl, expected: PairedCamera, offer: String
    ): Pair<String, LiveSession?> {
        var session: LiveSession? = null
        try {
            val answer = withContext(Dispatchers.IO) {
                // Never rediscover here. The caller must gather new candidates after a switch.
                val request = getBuilder(target, "/api/whep")
                    .header("Authorization", authorization(target, expected.token))
                    .post(oneShot(offer, "application/sdp"))
                if (target.host == AWAY) request.header("X-Perch-Away", "1")
                val call = target.reads.newCall(request.build())
                val paired = camera() // Tunnel lookup can overlap pairing retirement.
                if (paired.id != expected.id || paired.token != expected.token || paired.service != expected.service) {
                    throw CancellationException("Camera pairing changed")
                }
                // The same URL can exist on two LANs. A tunnel can also change its local port.
                if (cachedRoute() !== target || call.request().url != endpoint) throw IOException("Live route changed")
                // Capture Location even on retirement so the original session can still be closed.
                call.execute().use { result ->
                    failOnError(result, target.host)
                    result.header("Location")?.takeIf(LIVE_PATH::matches)?.let { path ->
                        session = LiveSession(URL(result.request.url.toUrl(), path), expected, target.host == AWAY)
                    }
                    val answer = result.body?.string() ?: throw IOException("Unreadable answer")
                    target.checkCurrent()
                    answer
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
        val direct = !session.viaTunnel && endpoint.host != "127.0.0.1"
        val builder = streams.newBuilder().proxy(Proxy.NO_PROXY)
        if (direct) {
            // Two Wi-Fi networks can have identical IPs. Bind both connections and DNS to one network.
            val network = captureNetwork() ?: return@withContext
            network.bind(builder)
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
        readGet(currentRoute(), "/api/events/$eventId/snapshot", ::readSnapshotResponse)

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
        readGet(currentRoute(), "/api/events/$eventId/audio", ::readVoiceResponse)

    suspend fun messageAudio(id: String): ByteArray =
        readGet(currentRoute(), "/api/messages/$id/audio", ::readVoiceResponse)

    suspend fun downloadClip(clipId: Long, out: OutputStream) = withContext(Dispatchers.IO) {
        val target = currentRoute()
        val request = getBuilder(target, "/api/clips/$clipId/video")
            .header("Authorization", authorization(target)).header("Accept-Encoding", "identity").build()
        executeCancellable(target.reads, request) { result ->
            target.checkCurrent()
            failOnError(result, target.host)
            val body = result.body ?: throw IOException("Missing clip")
            val expected = body.contentLength()
            var copied = 0L
            body.byteStream().use { input ->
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
        }
    }

    private fun getBuilder(route: Route, path: String): Request.Builder = try {
        route.checkCurrent()
        Request.Builder().url(address(route.host, path))
    } catch (e: IllegalArgumentException) {
        throw IOException("Invalid camera address", e)
    }

    private suspend fun readMetadata(route: Route, path: String): String =
        readGet(route, path, { readMetadataResponse(it, path) }, route.metadata)

    private suspend fun <T> readGet(
        route: Route,
        path: String,
        read: (ResponseBody) -> T,
        client: OkHttpClient = route.reads
    ): T {
        val request = getBuilder(route, path).header("Authorization", authorization(route)).build()
        return executeCancellable(client, request) { result ->
            route.checkCurrent()
            failOnError(result, route.host)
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

    private suspend fun request(route: Route, method: String, path: String, body: String? = null): String {
        val request = getBuilder(route, path).header("Authorization", authorization(route))
            .method(method, body?.let { oneShot(it, "application/json") }).build()
        return executeCancellable(route.reads, request) { result ->
            failOnError(result, route.host)
            result.body?.string() ?: throw IOException("Unreadable answer")
        }
    }

    private fun refused(host: String, token: String) =
        refusals[host]?.let { it.token == token && System.nanoTime() - it.untilNs < 0 } == true

    private fun authorization(route: Route, token: String = camera().token): String {
        route.checkCurrent()
        if (refused(route.host, token)) throw CameraHttpException(401)
        return "Bearer $token"
    }

    // Check the status before reading any payload. Error bodies are untrusted and can be unbounded.
    internal fun failOnError(response: Response, host: String) {
        // Status discovery tries several addresses. Only its final result counts.
        try {
            failOnError(response.code, host)
        } catch (e: CameraHttpException) {
            if (e.deniesAccess && response.request.url.encodedPath != "/api/status") refusalsSeen.update { it + 1 }
            throw e
        }
    }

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

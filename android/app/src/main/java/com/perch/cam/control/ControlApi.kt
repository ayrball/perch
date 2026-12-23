package com.perch.cam.control

import com.perch.cam.data.AlertEvent
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.VideoQuality
import com.perch.cam.streaming.BadOfferException
import com.perch.cam.streaming.TooManyViewersException
import com.perch.cam.streaming.WhepAnswer
import com.perch.cam.util.MiniJson
import java.io.File
import java.security.MessageDigest

/** What the control API can do on the phone. Implemented by the recording service. */
interface ControlBackend {
    suspend fun status(): StatusSnapshot

    /** Newest first; [from] is inclusive and [to] exclusive, in epoch milliseconds. */
    suspend fun events(limit: Int, from: Long, to: Long): List<AlertEvent>
    suspend fun event(id: Long): AlertEvent?

    /** Saved clips that overlap the time range, newest first. */
    suspend fun clips(from: Long, to: Long): List<RecordingItem>
    suspend fun clip(id: Long): RecordingItem?

    /** When the segment being recorded right now started, or null while nothing is recording. */
    fun currentClipStart(): Long?

    fun settings(): RemoteSettings
    fun updateSettings(change: RemoteSettingsChange)

    suspend fun openLive(offerSdp: String): WhepAnswer
    suspend fun closeLive(sessionId: String): Boolean

    /** Sets the torch (toggles when [on] is null). Returns false if the active camera has no flash. */
    fun setFlashlight(on: Boolean?): Boolean
    fun startSiren(seconds: Int)
    fun stopSiren()
    fun flipCamera()
    fun setQuality(quality: VideoQuality)
}

class ControlApi(
    private val backend: ControlBackend,
    private val clock: () -> Long = System::currentTimeMillis,
    private val tokenProvider: () -> String
) {
    data class Request(
        val method: String,
        val path: String,
        val query: Map<String, String> = emptyMap(),
        /** Header names lower-cased. */
        val headers: Map<String, String> = emptyMap(),
        val body: String = ""
    )

    data class Response(
        val status: Int,
        val body: String,
        val contentType: String = JSON,
        val headers: List<String> = emptyList(),
        /** Sent instead of [body], with support for byte ranges. */
        val file: File? = null
    )

    companion object {
        const val DEFAULT_SIREN_SECONDS = 10
        const val MAX_SIREN_SECONDS = 60
        const val DEFAULT_EVENT_LIMIT = 50
        const val MAX_EVENT_LIMIT = 500
        const val JSON = "application/json; charset=utf-8"
        private const val SDP = "application/sdp"
        private const val LIVE_PATH = "/api/whep"

        /** A browser's video offer is far bigger than any other request. */
        fun maxBodyBytes(path: String): Int = if (path.trimEnd('/') == LIVE_PATH) 64 * 1024 else 4 * 1024
    }

    fun isAuthorized(headers: Map<String, String>): Boolean {
        val expected = tokenProvider()
        if (expected.isBlank()) return false
        val header = headers["authorization"] ?: return false
        if (!header.startsWith("Bearer ", ignoreCase = true)) return false
        val presented = header.substring(7).trim()
        // Constant-time comparison so response timing does not leak the token.
        return MessageDigest.isEqual(presented.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    suspend fun handle(request: Request): Response {
        if (!isAuthorized(request.headers)) return error(401, "Unauthorized")

        val route = request.path.trimEnd('/')
        val method = request.method.uppercase()

        return when (route) {
            "/api/status" -> allow(method, "GET") { ok(backend.status().toJsonMap()) }
            "/api/events" -> allow(method, "GET") {
                val limit = (request.query["limit"]?.toIntOrNull() ?: DEFAULT_EVENT_LIMIT)
                    .coerceIn(1, MAX_EVENT_LIMIT)
                val from = request.query["from"]?.toLongOrNull() ?: 0L
                val to = request.query["to"]?.toLongOrNull() ?: Long.MAX_VALUE
                if (from >= to) return@allow error(400, "\"from\" must be before \"to\"")
                ok(eventsWithClips(limit, from, to))
            }
            "/api/settings" -> when (method) {
                "GET" -> ok(backend.settings().toJsonMap())
                "POST" -> {
                    val body = parseBody(request.body) ?: return error(400, "Body must be a JSON object")
                    when (val parsed = RemoteSettingsChange.parse(body)) {
                        is RemoteSettingsChange.Parsed.Invalid -> error(400, parsed.message)
                        is RemoteSettingsChange.Parsed.Valid -> {
                            backend.updateSettings(parsed.change)
                            ok(backend.settings().toJsonMap())
                        }
                    }
                }
                else -> error(405, "Use GET or POST for this endpoint")
            }
            LIVE_PATH -> allow(method, "POST") { openLive(request.body) }
            "/api/flashlight" -> allow(method, "POST") {
                val body = parseBody(request.body) ?: return@allow error(400, "Body must be a JSON object")
                val on = body["on"]
                if (on != null && on !is Boolean) return@allow error(400, "\"on\" must be true or false")
                if (!backend.setFlashlight(on as Boolean?)) {
                    error(409, "The active camera has no flashlight")
                } else {
                    ok(backend.status().toJsonMap())
                }
            }
            "/api/siren" -> allow(method, "POST") {
                val body = parseBody(request.body) ?: return@allow error(400, "Body must be a JSON object")
                val seconds = when (val raw = body["seconds"]) {
                    null -> DEFAULT_SIREN_SECONDS
                    is Number -> raw.toInt()
                    else -> return@allow error(400, "\"seconds\" must be a number")
                }.coerceIn(1, MAX_SIREN_SECONDS)
                backend.startSiren(seconds)
                ok(backend.status().toJsonMap())
            }
            "/api/siren/stop" -> allow(method, "POST") {
                backend.stopSiren()
                ok(backend.status().toJsonMap())
            }
            "/api/camera/flip" -> allow(method, "POST") {
                backend.flipCamera()
                ok(backend.status().toJsonMap())
            }
            "/api/quality" -> allow(method, "POST") {
                val body = parseBody(request.body) ?: return@allow error(400, "Body must be a JSON object")
                val quality = body["quality"] as? String
                if (VideoQuality.parseOrNull(quality) == null) {
                    return@allow error(400, "\"quality\" must be one of ${VideoQuality.labels.joinToString()}")
                }
                backend.setQuality(VideoQuality.fromLabel(quality))
                ok(backend.status().toJsonMap())
            }
            else -> itemRoute(method, route)
        }
    }

    /** Routes that carry an id. Files are only ever found by database id, never by a path. */
    private suspend fun itemRoute(method: String, route: String): Response {
        val parts = route.removePrefix("/api/").split('/')
        return when {
            parts.size == 2 && parts[0] == "whep" -> allow(method, "DELETE") {
                if (backend.closeLive(parts[1])) ok(mapOf("closed" to true)) else error(404, "Not found")
            }
            parts.size == 3 && parts[0] == "events" && parts[2] == "snapshot" -> allow(method, "GET") {
                file(parts[1].toLongOrNull()?.let { backend.event(it) }?.snapshotPath, "image/jpeg")
            }
            parts.size == 3 && parts[0] == "clips" && parts[2] == "video" -> allow(method, "GET") {
                val clip = parts[1].toLongOrNull()?.let { backend.clip(it) }
                file(clip?.takeIf { it.localAvailable }?.filePath, "video/mp4")
            }
            else -> error(404, "Not found")
        }
    }

    private fun file(path: String?, contentType: String): Response {
        val file = path?.let(::File)?.takeIf { it.isFile } ?: return error(404, "Not found")
        return Response(200, "", contentType, file = file)
    }

    private suspend fun openLive(offer: String): Response {
        if (!offer.startsWith("v=0")) return error(400, "Body must be an SDP offer")
        return try {
            val answer = backend.openLive(offer)
            Response(201, answer.sdp, SDP, listOf("Location: $LIVE_PATH/${answer.sessionId}"))
        } catch (e: TooManyViewersException) {
            error(503, "Too many people are watching this camera")
        } catch (e: BadOfferException) {
            error(400, "Invalid SDP offer")
        }
    }

    private suspend fun eventsWithClips(limit: Int, from: Long, to: Long): List<Map<String, Any?>> {
        val events = backend.events(limit, from, to)
        if (events.isEmpty()) return emptyList()
        val clips = backend.clips(events.minOf { it.timestamp }, events.maxOf { it.timestamp } + 1)
        val matcher = ClipMatcher(clips, backend.currentClipStart(), clock())
        return events.map { it.toJsonMap() + matcher.match(it).toJsonMap() }
    }

    private inline fun allow(method: String, expected: String, block: () -> Response): Response =
        if (method == expected) block() else error(405, "Use $expected for this endpoint")

    /** An empty body is an empty object; anything else must be a valid JSON object. */
    private fun parseBody(raw: String): Map<String, Any?>? =
        if (raw.isBlank()) emptyMap() else MiniJson.parseObject(raw)

    private fun ok(value: Any?) = Response(200, MiniJson.stringify(value))

    private fun error(status: Int, message: String) =
        Response(status, MiniJson.stringify(mapOf("error" to message)))
}

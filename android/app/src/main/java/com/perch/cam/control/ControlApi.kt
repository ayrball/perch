package com.perch.cam.control

import com.perch.cam.data.AlertEvent
import com.perch.cam.data.CLIP_RANGE_LIMIT
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import com.perch.cam.away.AwayKeys
import com.perch.cam.streaming.BadOfferException
import com.perch.cam.streaming.TooManyViewersException
import com.perch.cam.streaming.WhepAnswer
import com.perch.cam.util.MiniJson
import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.SavedMessage
import java.io.File
import java.security.MessageDigest

/** What the control API can do on the phone. Implemented by the recording service. */
interface ControlBackend {
    suspend fun status(): StatusSnapshot
    fun accessHistory(): List<String> = emptyList()
    fun revokeFamily(id: String): Boolean = false

    /** Newest first; [from] is inclusive and [to] exclusive, in epoch milliseconds. */
    suspend fun events(limit: Int, from: Long, to: Long): List<AlertEvent>
    suspend fun event(id: Long): AlertEvent?

    /** Saved clips that overlap the time range, newest first. */
    suspend fun clips(from: Long, to: Long): List<RecordingItem>
    /** Up to [limit] available rows in descending ID order, excluding [before]. */
    suspend fun recordings(before: Long?, limit: Int): List<RecordingItem> = emptyList()
    suspend fun clip(id: Long): RecordingItem?

    /** When the segment being recorded right now started, or null while nothing is recording. */
    fun currentClipStart(): Long?

    fun settings(): RemoteSettings
    fun updateSettings(change: (PerchSettings) -> PerchSettings)

    /** [away]: the viewer is on another network. */
    suspend fun openLive(offerSdp: String, away: Boolean): WhepAnswer
    suspend fun familyLive(offerSdp: String, token: String, away: Boolean): WhepAnswer = openLive(offerSdp, away)
    suspend fun closeLive(sessionId: String): Boolean

    /** Sets the torch (toggles when [on] is null). Returns false if the active camera has no flash. */
    fun setFlashlight(on: Boolean?): Boolean
    fun startSiren(seconds: Int)
    fun stopSiren()
    fun flipCamera()

    /** Null leaves a value as it is. Values out of range go to the nearest possible one. False while the camera is starting. */
    fun adjustCamera(zoom: Float?, exposure: Int?): Boolean
    /** A point of the picture, 0..1. False when this camera has a fixed focus. */
    fun focusAt(x: Float, y: Float): Boolean
    fun restartCamera()

    fun messages(): List<SavedMessage>
    fun addTextMessage(text: String): SavedMessage?
    fun addVoiceMessage(name: String, audio: ByteArray, seconds: Int): SavedMessage?
    fun removeMessage(id: String): Boolean
    fun messageAudio(id: String): File?
    /** Says it through the camera phone's speaker; returns at once. */
    fun play(message: SavedMessage)
    /** What the visitor said, for an event of type MESSAGE. */
    fun visitorMessage(event: AlertEvent): File?
}

class ControlApi(
    private val backend: ControlBackend,
    private val clock: () -> Long = System::currentTimeMillis,
    private val guests: () -> List<FamilyCode> = { emptyList() },
    private val audit: (String, String) -> Unit = { _, _ -> },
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
        val file: File? = null,
        /** The connection stays open and new events are sent over it. */
        val stream: Boolean = false
    )

    companion object {
        const val DEFAULT_SIREN_SECONDS = 10
        const val MAX_SIREN_SECONDS = 60
        private const val DEFAULT_RECORDING_LIMIT = 50
        private const val MAX_RECORDING_LIMIT = 100
        private val DRIVE_ID = Regex("[A-Za-z0-9_-]{1,200}")
        const val DEFAULT_EVENT_LIMIT = 50
        const val MAX_EVENT_LIMIT = 500
        const val JSON = "application/json; charset=utf-8"
        private const val SDP = "application/sdp"
        private const val LIVE_PATH = "/api/whep"
        /** The only path that needs no access code. */
        const val HELLO_PATH = "/api/hello"

        private const val MESSAGES_PATH = "/api/messages"

        /** A browser's video offer and a recorded message are far bigger than any other request. */
        fun maxBodyBytes(path: String): Int = when (path.trimEnd('/')) {
            LIVE_PATH -> 64 * 1024
            MESSAGES_PATH -> MessageStore.MAX_AUDIO_BYTES * 4 / 3 + 4 * 1024 // as Base64
            else -> 4 * 1024
        }
    }

    // Session IDs are opaque. Only the family code that opened one may close it.
    private val familySessions = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 128
    }

    fun isAuthorized(headers: Map<String, String>) = authorizedCode(headers) != null

    internal fun canStreamEvents(authorization: String): Boolean {
        val code = authorizedCode(mapOf("authorization" to authorization)) ?: return false
        return code.isEmpty() || guests().any { it.token == code && it.clips }
    }

    private fun authorizedCode(headers: Map<String, String>): String? {
        val expected = tokenProvider()
        if (expected.isBlank()) return null
        val header = headers["authorization"] ?: return null
        if (!header.startsWith("Bearer ", ignoreCase = true)) return null
        val presented = header.substring(7).trim()
        // Constant-time comparison so response timing does not leak the token.
        fun matches(code: String) = MessageDigest.isEqual(presented.toByteArray(), code.toByteArray())
        return if (matches(expected)) "" else guests().firstOrNull { matches(it.token) }?.token
    }

    suspend fun handle(request: Request): Response {
        if (request.path == HELLO_PATH) return hello(request)
        val code = authorizedCode(request.headers) ?: return error(401, "Unauthorized")
        val guest = if (code.isEmpty()) null else guests().firstOrNull { it.token == code } ?: return error(401, "Unauthorized")

        val route = request.path.trimEnd('/')
        val method = request.method.uppercase()

        if (guest != null && !guest.allows(method, route, request.body)) return error(403, "This family code does not allow that")
        return when (route) {
            "/api/status" -> allow(method, "GET") {
                val status = backend.status().toJsonMap()
                if (guest == null) ok(status) else ok((status - "backup" - "deviceName" - "autoRestarts" - "lastAutoRestart" - "cameraUnavailable" - "recordingGap") +
                    mapOf("canHear" to false, "access" to if (guest.clips) "clips" else "live"))
            }
            "/api/family" -> allow(method, "GET") {
                ok(mapOf("codes" to guests().map { mapOf("id" to it.id, "name" to it.name, "clips" to it.clips) },
                    "history" to backend.accessHistory()))
            }
            "/api/recordings" -> allow(method, "GET") {
                val before = request.query["before"]?.let { raw ->
                    raw.toLongOrNull()?.takeIf { it > 0 }
                        ?: return@allow error(400, "before must be a positive recording ID")
                }
                val limit = request.query["limit"]?.let { raw ->
                    raw.toIntOrNull()?.takeIf { it in 1..MAX_RECORDING_LIMIT }
                        ?: return@allow error(400, "limit must be between 1 and $MAX_RECORDING_LIMIT")
                } ?: DEFAULT_RECORDING_LIMIT
                val rows = backend.recordings(before, limit + 1).mapNotNull { row ->
                    if (row.uploadStatus == UploadStatus.PRIVATE_LOCAL &&
                        (!row.recovered || !row.localAvailable || row.driveFileId != null)
                    ) return@mapNotNull null
                    val driveId = row.driveFileId?.takeIf(DRIVE_ID::matches)
                    if (!row.localAvailable && driveId == null) null else row.copy(driveFileId = driveId)
                }
                val items = rows.take(limit).map { row ->
                    val state = if (row.localAvailable) "ready" else "drive_only"
                    val item = ClipMatcher.Match(state, row).toJsonMap() + ("recovered" to row.recovered)
                    if (row.uploadStatus == UploadStatus.PRIVATE_LOCAL) item + ("privateLocal" to true) else item
                }
                val nextBefore = if (rows.size > limit) rows[limit - 1].id else null
                ok(mapOf("items" to items, "nextBefore" to nextBefore))
            }
            "/api/events" -> allow(method, "GET") {
                val limit = (request.query["limit"]?.toIntOrNull() ?: DEFAULT_EVENT_LIMIT)
                    .coerceIn(1, MAX_EVENT_LIMIT)
                val from = request.query["from"]?.toLongOrNull() ?: 0L
                val to = request.query["to"]?.toLongOrNull() ?: Long.MAX_VALUE
                if (from >= to) return@allow error(400, "\"from\" must be before \"to\"")
                ok(eventsWithClips(limit, from, to, family = guest != null))
            }
            "/api/events/stream" -> allow(method, "GET") { Response(200, "", "text/event-stream", stream = true) }
            "/api/settings" -> when (method) {
                "GET" -> ok(backend.settings().toJsonMap())
                "POST" -> {
                    val body = parseBody(request.body) ?: return error(400, "Body must be a JSON object")
                    when (val parsed = RemoteSettings.parse(body)) {
                        is RemoteSettings.Parsed.Invalid -> error(400, parsed.message)
                        is RemoteSettings.Parsed.Valid -> {
                            backend.updateSettings(parsed.change)
                            ok(backend.settings().toJsonMap())
                        }
                    }
                }
                else -> error(405, "Use GET or POST for this endpoint")
            }
            LIVE_PATH -> allow(method, "POST") {
                val response = openLive(request.body, request.headers["x-perch-away"] == "1", code)
                if (response.status == 201) {
                    if (authorizedCode(request.headers) != code) {
                        response.headers.firstOrNull()?.substringAfterLast('/')?.let { backend.closeLive(it) }
                        return@allow error(401, "Code changed")
                    }
                    if (guest != null) response.headers.firstOrNull()?.substringAfterLast('/')?.let { id ->
                        synchronized(familySessions) { familySessions[id] = guest.id }
                    }
                    audit(guest?.name ?: "Owner", if ("m=video" in request.body) "Live view" else "Audio")
                }
                response
            }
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
            "/api/camera" -> allow(method, "POST") { adjustCamera(request.body) }
            "/api/camera/restart" -> allow(method, "POST") {
                backend.restartCamera()
                ok(backend.status().toJsonMap())
            }
            "/api/recording" -> allow(method, "POST") {
                val on = parseBody(request.body)?.get("on") as? Boolean ?: return@allow error(400, "\"on\" must be true or false")
                backend.updateSettings { it.copy(continuousRecording = on) }
                ok(backend.status().toJsonMap())
            }
            "/api/say" -> allow(method, "POST") {
                val text = (parseBody(request.body)?.get("text") as? String)?.let(MessageStore::clean)
                    ?: return@allow error(400, "\"text\" must have 1 to ${MessageStore.MAX_TEXT} characters")
                backend.play(SavedMessage("once", text, text))
                ok(mapOf("said" to text))
            }
            MESSAGES_PATH -> when (method) {
                "GET" -> ok(backend.messages().map { it.toJsonMap() })
                "POST" -> addMessage(request.body)
                else -> error(405, "Use GET or POST for this endpoint")
            }
            else -> itemRoute(method, route, guest)
        }
    }

    /** Shows a viewer that this is its camera, before the viewer sends its code. */
    private suspend fun hello(request: Request): Response {
        val challenge = request.query["challenge"].orEmpty()
        val token = request.query["guest"]?.let { id -> guests().firstOrNull { it.id == id }?.token } ?: tokenProvider()
        if (token.isBlank()) return error(404, "Not found")
        if (!AwayKeys.isChallenge(challenge)) return error(400, "\"challenge\" must have 32 hexadecimal digits")
        return ok(mapOf("cameraId" to backend.status().cameraId, "proof" to AwayKeys(token).proof(challenge)))
    }

    /** Routes that carry an id. Files are only ever found by database id, never by a path. */
    private suspend fun itemRoute(method: String, route: String, guest: FamilyCode?): Response {
        val parts = route.removePrefix("/api/").split('/')
        return when {
            parts.size == 2 && parts[0] == "family" -> allow(method, "DELETE") {
                if (backend.revokeFamily(parts[1])) ok(mapOf("revoked" to true)) else error(404, "Unknown code")
            }
            parts.size == 2 && parts[0] == "whep" -> allow(method, "DELETE") {
                val id = parts[1]
                synchronized(familySessions) {
                    if (guest != null && familySessions[id] != guest.id) return@allow error(403, "Not your live session")
                    familySessions.remove(id)
                }
                if (backend.closeLive(parts[1])) ok(mapOf("closed" to true)) else error(404, "Not found")
            }
            parts.size == 3 && parts[0] == "events" && parts[2] == "snapshot" -> allow(method, "GET") {
                file(parts[1].toLongOrNull()?.let { backend.event(it) }?.snapshotPath, "image/jpeg")
            }
            parts.size == 3 && parts[0] == "events" && parts[2] == "audio" -> allow(method, "GET") {
                file(parts[1].toLongOrNull()?.let { backend.event(it) }?.let(backend::visitorMessage)?.path, "audio/mp4")
            }
            parts.size == 2 && parts[0] == "messages" -> allow(method, "DELETE") {
                if (backend.removeMessage(parts[1])) ok(mapOf("removed" to true)) else error(404, "Not found")
            }
            parts.size == 3 && parts[0] == "messages" && parts[2] == "audio" -> allow(method, "GET") {
                file(backend.messageAudio(parts[1])?.path, "audio/mp4")
            }
            parts.size == 3 && parts[0] == "messages" && parts[2] == "play" -> allow(method, "POST") {
                val message = backend.messages().firstOrNull { it.id == parts[1] } ?: return@allow error(404, "Not found")
                backend.play(message)
                ok(mapOf("said" to message.name))
            }
            parts.size == 3 && parts[0] == "clips" && parts[2] == "video" -> allow(method, "GET") {
                val clip = parts[1].toLongOrNull()?.let { backend.clip(it) }
                file(clip?.takeIf { it.localAvailable && (guest == null || it.visibleToFamily()) }?.filePath, "video/mp4")
            }
            else -> error(404, "Not found")
        }
    }

    private suspend fun adjustCamera(raw: String): Response {
        val body = parseBody(raw) ?: return error(400, "Body must be a JSON object")
        val zoom = body["zoom"]?.let { (it as? Number)?.toFloat() ?: return error(400, "\"zoom\" must be a number") }
        val exposure = body["exposure"]?.let { (it as? Number)?.toInt() ?: return error(400, "\"exposure\" must be a number") }
        if ((zoom != null || exposure != null) && !backend.adjustCamera(zoom, exposure)) return error(409, "The camera is starting. Try again in a moment.")
        body["focus"]?.let { focus ->
            val x = ((focus as? Map<*, *>)?.get("x") as? Number)?.toFloat()?.takeIf { it in 0f..1f }
            val y = ((focus as? Map<*, *>)?.get("y") as? Number)?.toFloat()?.takeIf { it in 0f..1f }
            if (x == null || y == null) return error(400, "\"focus\" must have x and y from 0 to 1")
            if (!backend.focusAt(x, y)) return error(409, "This camera has a fixed focus")
        }
        return ok(backend.status().toJsonMap())
    }

    private fun addMessage(raw: String): Response {
        val body = parseBody(raw) ?: return error(400, "Body must be a JSON object")
        val audio = body["audio"] as? String
        val added = if (audio != null) {
            val bytes = try {
                java.util.Base64.getDecoder().decode(audio)
            } catch (e: IllegalArgumentException) {
                return error(400, "\"audio\" must be Base64")
            }
            backend.addVoiceMessage(body["name"] as? String ?: "", bytes, (body["seconds"] as? Number)?.toInt() ?: 0)
        } else {
            backend.addTextMessage(body["text"] as? String ?: "")
        } ?: return error(400, "The message is empty or too long, or ${MessageStore.MAX_MESSAGES} are stored already")
        return Response(201, MiniJson.stringify(added.toJsonMap()))
    }

    private fun file(path: String?, contentType: String): Response {
        val file = path?.let(::File)?.takeIf { it.isFile } ?: return error(404, "Not found")
        return Response(200, "", contentType, file = file)
    }

    private suspend fun openLive(offer: String, away: Boolean, code: String): Response {
        if (!offer.startsWith("v=0")) return error(400, "Body must be an SDP offer")
        return try {
            val answer = if (code.isNotEmpty()) backend.familyLive(offer, code, away) else backend.openLive(offer, away)
            Response(201, answer.sdp, SDP, listOf("Location: $LIVE_PATH/${answer.sessionId}"))
        } catch (e: TooManyViewersException) {
            error(503, "Too many people are watching this camera")
        } catch (e: BadOfferException) {
            error(400, "Invalid SDP offer")
        }
    }

    private fun RecordingItem.visibleToFamily() = uploadStatus != UploadStatus.PRIVATE_LOCAL

    private suspend fun eventsWithClips(limit: Int, from: Long, to: Long, family: Boolean): List<Map<String, Any?>> {
        val events = backend.events(limit, from, to)
        if (events.isEmpty()) return emptyList()
        val current = backend.currentClipStart()
        val now = clock()
        // A full result can omit an older, overlapping file even for an event after
        // the last returned start. Split by event times until each window fits.
        suspend fun window(start: Long, end: Long): ClipMatcher? {
            val clips = backend.clips(start, end + 1)
            if (start != end && clips.size >= CLIP_RANGE_LIMIT) return null
            // Hiding private clips before matching can link the event to older shared footage.
            return ClipMatcher(clips, current, now)
        }
        val ordered = events.sortedBy { it.timestamp }
        val matches = mutableMapOf<AlertEvent, ClipMatcher.Match>()
        suspend fun collect(page: List<AlertEvent>) {
            val start = page.first().timestamp
            val matcher = window(start, page.last().timestamp)
            if (matcher != null) {
                for (event in page) matches[event] = matcher.match(event)
                return
            }
            val middle = page.size / 2
            collect(page.subList(0, middle))
            collect(page.subList(middle, page.size))
        }
        collect(ordered)
        return events.map { event ->
            val match = matches.getValue(event)
            event.toJsonMap() + (if (family) match.forFamily() else match).toJsonMap()
        }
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

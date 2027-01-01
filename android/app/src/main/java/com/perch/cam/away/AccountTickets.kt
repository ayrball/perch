package com.perch.cam.away

import com.perch.cam.BuildConfig
import com.perch.cam.util.MiniJson
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The paired camera can suggest a service. Only the build can choose where an access token goes. */
internal class AccountConfig private constructor(
    val service: String, val domain: String, val audience: String, val clientId: String
) {
    fun matches(address: String): Boolean = address == service

    companion object {
        fun create(address: String?, domain: String, audience: String, clientId: String): AccountConfig? {
            val service = ServiceAddress.clean(address) ?: return null
            if (!service.startsWith("https://") || service.toHttpUrlOrNull() == null) return null
            if (domain.isBlank() || audience.isBlank() || clientId.isBlank() || audience == clientId) return null
            return AccountConfig(service, domain, audience, clientId)
        }

        val configured by lazy {
            create(PerchService.address, BuildConfig.AUTH0_DOMAIN, BuildConfig.AUTH0_AUDIENCE, BuildConfig.AUTH0_CLIENT_ID)
        }
    }
}

/**
 * Spaces out the attempts of a viewer that can't reach its camera. An account has 60 viewer tickets
 * a day, and a phone that tries without a pause would use them in an hour. account.ts does the same.
 */
internal class TicketPace(private val now: () -> Long) {
    private class Attempts(val count: Int, val next: Long)
    private val attempts = HashMap<String, Attempts>()
    private val asked = HashMap<String, Long>()

    @Synchronized
    fun mayTry(room: String): Boolean {
        val time = now()
        val before = asked.put(room, time)
        // Nothing asked for a while, so somebody opened the app again. Alerts ask every 5 minutes or sooner.
        val back = before != null && time - before >= BACK_MS
        return back || time >= (attempts[room]?.next ?: Long.MIN_VALUE)
    }

    /** Only an issued ticket counts, not a failed sign-in or a service that can't be reached. */
    @Synchronized
    fun used(room: String) {
        val count = attempts[room]?.count ?: 0
        attempts[room] = Attempts(count + 1, now() + PAUSES[count.coerceAtMost(PAUSES.lastIndex)] * 60_000L)
    }

    /** The camera answered. */
    @Synchronized fun forget(room: String) { attempts.remove(room) }

    /** Another network can have a way to the camera. */
    @Synchronized fun forgetAll() = attempts.clear()

    private companion object {
        const val BACK_MS = 10 * 60_000L
        val PAUSES = intArrayOf(0, 0, 0, 1, 2, 4, 8, 15, 30)
    }
}

internal class TicketFailure(val status: Int) : IOException("Could not obtain a Perch ticket ($status)")

internal class AccountTickets(private val config: AccountConfig, base: OkHttpClient = OkHttpClient()) {
    private val client = base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    /** Run on IO. A ticket belongs to exactly one handshake. Never cache or log it. */
    fun issue(service: String, room: String, role: String, accessToken: String, shared: Boolean = false): String {
        require(config.matches(service) && service.startsWith("https://"))
        require(ROOM.matches(room) && role in setOf("camera", "viewer"))
        require(accessToken.isNotBlank() && accessToken.length <= 8192 && accessToken.all { it in '!'..'~' })
        val body = MiniJson.stringify(mapOf("room" to room, "role" to role) + if (shared) mapOf("shared" to true) else emptyMap())
        val request = Request.Builder()
            .url("${config.service}/v1/tickets")
            .header("Authorization", "Bearer $accessToken")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code != 201) throw TicketFailure(response.code)
            val source = response.body?.source() ?: throw TicketFailure(201)
            if (source.request(2049)) throw TicketFailure(201)
            val ticket = MiniJson.parseObject(source.readUtf8())?.get("ticket") as? String
            return ticket?.takeIf(TICKET::matches) ?: throw TicketFailure(201)
        }
    }

    companion object {
        private val ROOM = Regex("[0-9a-f]{64}")
        private val TICKET = Regex("""[0-9a-f]{64}\.[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}""")
    }
}

internal fun roomRequest(
    service: String, room: String, role: String, auth: String, ticket: String?,
    config: AccountConfig? = AccountConfig.configured
): Request {
    // Enforce both directions at the final network boundary, including future callers.
    require((config?.matches(service) == true) == (ticket != null))
    return Request.Builder()
        .url("$service/v1/rooms/$room/$role")
        .header("Sec-WebSocket-Protocol", "perch1, key.$auth" + (ticket?.let { ", ticket.$it" } ?: ""))
        .build()
}

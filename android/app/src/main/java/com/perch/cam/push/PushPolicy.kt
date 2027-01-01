package com.perch.cam.push

import com.perch.cam.data.PhoneRole
import com.perch.cam.data.ViewerAlerts
import com.perch.cam.util.MiniJson
import java.util.UUID

/** A wake has no event type or camera identifier. It cannot satisfy a people-only filter. */
internal object PushPolicy {
    const val WINDOW_MS = 30_000L

    const val RETRIES = 3
    const val EXPIRY_MS = 90_000L

    fun pending(now: Long, started: Long, attempt: Int, consentId: String?, queuedId: String?) =
        started > 0 && now >= started && now - started < EXPIRY_MS && attempt in 0 until RETRIES &&
            !queuedId.isNullOrBlank() && consentId == queuedId

    fun recent(now: Long, previous: Long) = previous > 0 && now >= previous && now - previous < WINDOW_MS

    fun receives(role: PhoneRole, consent: String?, alerts: ViewerAlerts) =
        role == PhoneRole.VIEWER && consent == role.name && alerts == ViewerAlerts.ALL

    fun renew(previous: ViewerAlerts, current: ViewerAlerts, role: PhoneRole, consent: String?, signedIn: Boolean) =
        previous != ViewerAlerts.ALL && signedIn && receives(role, consent, current)

    fun sends(role: PhoneRole, consent: String?) = role == PhoneRole.CAMERA && consent == role.name

    fun show(data: Map<String, String>, now: Long, lastWake: Long, lastAlert: Long) =
        data["perch"] == "wake" && !recent(now, lastWake) && !recent(now, lastAlert)
}

/** Generate once per coalesced wake. A retry must never invent a replacement ID. */
internal data class WakeEvent(val eventId: UUID = UUID.randomUUID()) {
    companion object {
        fun restore(value: String?): WakeEvent? {
            val id = value?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
            return if (id.toString() == value) WakeEvent(id) else null
        }
    }
}

/** Closed set of request shapes. No recording, event or pairing data enters this API. */
internal enum class PushAction(val path: String) {
    REGISTER("/v1/push/register"), REMOVE("/v1/push/remove"), WAKE("/v1/push/wake");

    fun body(device: UUID? = null, token: String? = null, event: WakeEvent? = null): String = when (this) {
        REGISTER -> {
            require(!token.isNullOrBlank())
            MiniJson.stringify(mapOf("device" to requireNotNull(device).toString(), "token" to token))
        }
        REMOVE -> MiniJson.stringify(mapOf("device" to requireNotNull(device).toString()))
        WAKE -> MiniJson.stringify(mapOf("eventId" to requireNotNull(event).eventId.toString()))
    }
}

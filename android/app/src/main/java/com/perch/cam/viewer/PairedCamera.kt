package com.perch.cam.viewer

import com.perch.cam.away.PerchService
import com.perch.cam.away.ServiceAddress
import com.perch.cam.control.RemoteSettings
import com.perch.cam.data.PerchSettings
import com.perch.cam.util.MiniJson
import java.util.Base64

/** A camera this phone may watch. [token] gives full access to it. */
data class PairedCamera(
    val id: String,
    val name: String,
    val port: Int,
    val token: String,
    val hosts: List<String>,
    /** The Perch service that finds this camera from other networks, or null. */
    val service: String? = null
) {
    override fun toString() = "PairedCamera($id, $name)" // never the token, e.g. in a log

    internal fun toMap(): Map<String, Any?> =
        linkedMapOf("v" to 1, "id" to id, "name" to name, "port" to port, "token" to token, "hosts" to hosts).also { if (service != null) it["service"] = service }
}

/** This camera phone, as a viewer gets to know it. Null while nobody could reach it. */
fun PerchSettings.asPairedCamera(hosts: List<String>): PairedCamera? {
    val service = PerchService.of(this)
    if (hosts.isEmpty() && service == null) return null
    return PairedCamera(cameraId, cameraName, controlPort, controlToken, hosts.take(8), service)
}

/** The text inside the QR code. See docs/CONTROL_API.md. */
object PairingCode {
    private const val PREFIX = "perch1."
    private const val MAX_LENGTH = 4_000
    private val HOST = Regex("""[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?""")
    private val TOKEN = Regex("""[\x21-\x7E]{8,200}""")
    private val ID = Regex("""[A-Za-z0-9-]{1,64}""")

    fun encode(camera: PairedCamera): String =
        PREFIX + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MiniJson.stringify(camera.toMap()).toByteArray(Charsets.UTF_8))

    /** Null when [text] is not a complete, valid code. */
    fun parse(text: String): PairedCamera? {
        val clean = text.filterNot { it.isWhitespace() }
        if (!clean.startsWith(PREFIX) || clean.length > MAX_LENGTH) return null
        val json = try {
            String(Base64.getUrlDecoder().decode(clean.removePrefix(PREFIX)), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return MiniJson.parseObject(json)?.let(::fromMap)
    }

    internal fun cameraId(value: Any?): String? = (value as? String)?.takeIf(ID::matches)

    internal fun fromMap(m: Map<String, Any?>): PairedCamera? {
        if (m["v"] != 1L) return null
        val id = cameraId(m["id"]) ?: return null
        val token = (m["token"] as? String)?.takeIf(TOKEN::matches) ?: return null
        val port = (m["port"] as? Long)?.takeIf { it in 1..65535 }?.toInt() ?: return null
        val hosts = (m["hosts"] as? List<*>)?.map { h -> (h as? String)?.takeIf(::isHost) ?: return null }.orEmpty()
        val service = ServiceAddress.clean(m["service"] as? String)
        if (hosts.size > 8 || (hosts.isEmpty() && service == null)) return null
        val name = (m["name"] as? String)?.let(RemoteSettings::cleanName) ?: "Camera"
        return PairedCamera(id, name, port, token, hosts.distinct(), service)
    }

    fun isHost(host: String) = HOST.matches(host)
}

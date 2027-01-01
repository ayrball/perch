package com.perch.cam.control

import android.content.Context
import com.perch.cam.data.PerchPreferences
import com.perch.cam.util.MiniJson
import java.util.UUID

/** One code per guest. The public selector lets the phone answer a LAN challenge before login. */
class FamilyCode(val token: String, val name: String, val clips: Boolean) {
    val id = token.substringBefore('.')
    fun allows(method: String, route: String, body: String): Boolean = when (method) {
        "GET" -> route == "/api/status" || (clips && (route == "/api/events" ||
            route == "/api/events/stream" || media.matches(route)))
        "POST" -> route == "/api/whep" && "m=video" in body && !body.contains("m=audio", ignoreCase = true)
        "DELETE" -> session.matches(route)
        else -> false
    }

    companion object {
        private val media = Regex("/api/(events/[0-9]+/snapshot|clips/[0-9]+/video)")
        private val session = Regex("/api/whep/[a-zA-Z0-9-]+")
        private val pattern = Regex("g[a-f0-9]{16}[.][A-Za-z0-9]{32}")
        fun isFamily(token: String) = pattern.matches(token)
        fun selector(token: String) = if (isFamily(token)) "&guest=" + token.substringBefore('.') else ""
        fun create(name: String, clips: Boolean) = FamilyCode(
            "g" + UUID.randomUUID().toString().replace("-", "").take(16) + "." + PerchPreferences.generateToken(),
            name.trim().take(32), clips
        )
        const val MAX = 5
        fun encode(codes: List<FamilyCode>) = MiniJson.stringify(mapOf("codes" to codes.take(MAX).map {
            mapOf("token" to it.token, "name" to it.name, "clips" to it.clips)
        }))
        fun decode(raw: String): List<FamilyCode> {
            if (raw.isBlank()) return emptyList()
            val list = MiniJson.parseObject(raw)?.get("codes") as? List<*> ?: return emptyList()
            return list.take(MAX).mapNotNull {
                val m = it as? Map<*, *> ?: return@mapNotNull null
                val token = m["token"] as? String ?: return@mapNotNull null
                if (!pattern.matches(token)) return@mapNotNull null
                FamilyCode(token, m["name"] as? String ?: return@mapNotNull null, m["clips"] == true)
            }
        }
    }
}

/** Local history records successful session starts, never tokens, addresses or request bodies. */
class AccessHistory(context: Context) {
    private val store = context.getSharedPreferences("perch_access", Context.MODE_PRIVATE)
    @Synchronized fun record(name: String, activity: String) {
        val rows = rows()
        store.edit().putString("entries", MiniJson.stringify(mapOf("rows" to
            (listOf("${java.text.DateFormat.getDateTimeInstance().format(java.util.Date())} · $name · $activity") + rows).take(50)))).apply()
    }
    fun rows() = (MiniJson.parseObject(store.getString("entries", "").orEmpty())?.get("rows") as? List<*>)?.filterIsInstance<String>().orEmpty()
}

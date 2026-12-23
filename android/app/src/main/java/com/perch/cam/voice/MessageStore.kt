package com.perch.cam.voice

import android.content.Context
import com.perch.cam.util.MiniJson
import java.io.File
import java.util.UUID

/** Something the camera phone can say: a text it speaks, or a recorded voice. */
data class SavedMessage(val id: String, val name: String, val text: String?, val seconds: Int = 0) {
    val isVoice: Boolean get() = text == null

    fun toJsonMap(): Map<String, Any?> = mapOf("id" to id, "name" to name, "text" to text, "seconds" to seconds)

    companion object {
        fun fromMap(m: Map<*, *>): SavedMessage? {
            val id = (m["id"] as? String)?.takeIf(ID::matches) ?: return null
            val name = m["name"] as? String ?: return null
            return SavedMessage(id, name, m["text"] as? String, (m["seconds"] as? Number)?.toInt() ?: 0)
        }

        val ID = Regex("[A-Za-z0-9-]{1,64}")
    }
}

/** The messages stored on the camera phone, so they can be played again from any viewer. */
class MessageStore(private val dir: File) {

    private val index = File(dir, "messages.json")

    @Synchronized
    fun all(): List<SavedMessage> {
        if (!index.exists()) return STARTERS
        val list = runCatching { MiniJson.parseObject(index.readText())?.get("messages") as? List<*> }.getOrNull() ?: return STARTERS
        return list.mapNotNull { (it as? Map<*, *>)?.let(SavedMessage::fromMap) }
    }

    fun find(id: String): SavedMessage? = all().firstOrNull { it.id == id }

    /** Null when the text is empty or too long, or the list is full. */
    @Synchronized
    fun addText(raw: String): SavedMessage? {
        val text = clean(raw) ?: return null
        return add(SavedMessage(UUID.randomUUID().toString(), text.take(NAME_LENGTH), text))
    }

    /** [audio] must be an MP4 audio file, which is what Android phones record. */
    @Synchronized
    fun addVoice(name: String, audio: ByteArray, seconds: Int): SavedMessage? {
        if (audio.size !in 100..MAX_AUDIO_BYTES || String(audio, 4, 4, Charsets.ISO_8859_1) != "ftyp") return null
        if (all().size >= MAX_MESSAGES) return null
        val message = SavedMessage(
            UUID.randomUUID().toString(), clean(name)?.take(NAME_LENGTH) ?: "Voice message", null, seconds.coerceIn(0, MAX_SECONDS)
        )
        dir.mkdirs()
        file(message.id).writeBytes(audio)
        return add(message)
    }

    @Synchronized
    fun remove(id: String): Boolean {
        val list = all()
        if (list.none { it.id == id }) return false
        save(list.filterNot { it.id == id })
        file(id).delete()
        return true
    }

    /** The recording of a voice message, or null. */
    fun audio(id: String): File? = find(id)?.takeIf { it.isVoice }?.let { file(it.id) }?.takeIf { it.isFile }

    private fun file(id: String) = File(dir, "$id.m4a")

    private fun add(message: SavedMessage): SavedMessage? {
        val list = all()
        if (list.size >= MAX_MESSAGES) return null
        save(list + message)
        return message
    }

    /** Written beside the old list and then swapped, so a crash never leaves half a list. */
    private fun save(list: List<SavedMessage>) {
        dir.mkdirs()
        val next = File(dir, "messages.tmp")
        next.writeText(MiniJson.stringify(mapOf("messages" to list.map { it.toJsonMap() })))
        if (!next.renameTo(index)) {
            index.delete()
            next.renameTo(index)
        }
    }

    companion object {
        @Volatile
        private var instance: MessageStore? = null

        /** One per app, so two writers never lose each other's change. */
        fun of(context: Context): MessageStore = instance ?: synchronized(this) {
            instance ?: MessageStore(File(context.applicationContext.filesDir, "messages")).also { instance = it }
        }

        const val MAX_MESSAGES = 30
        const val MAX_SECONDS = 30
        const val MAX_TEXT = 300
        const val MAX_AUDIO_BYTES = 300 * 1024
        private const val NAME_LENGTH = 60

        val STARTERS = listOf(
            SavedMessage("hello", "Hello. How can I help you?", "Hello. How can I help you?"),
            SavedMessage("coming", "One moment, please. Someone is coming.", "One moment, please. Someone is coming."),
            SavedMessage("package", "Please leave the package at the door.", "Please leave the package at the door. Thank you."),
            SavedMessage("private", "This is private. Please leave.", "This area is private and is being recorded. Please leave.")
        )

        fun clean(raw: String): String? =
            raw.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().takeIf { it.isNotEmpty() && it.length <= MAX_TEXT }
    }
}

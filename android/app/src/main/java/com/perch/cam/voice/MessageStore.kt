package com.perch.cam.voice

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.perch.cam.util.MiniJson
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.security.MessageDigest
import java.util.UUID

private fun syncAndroidDirectory(path: Path) {
    // Android reports Dalvik for ART too. Host JVMs (including Windows) have no android.system.Os.
    if (System.getProperty("java.vm.name") != "Dalvik") return
    try {
        // The trailing /. requires a directory even on SDKs without O_DIRECTORY.
        val fd = Os.open(path.resolve(".").toString(), OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    } catch (failure: ErrnoException) {
        throw IOException("Could not sync message directory", failure)
    }
}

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
class MessageStore internal constructor(
    private val dir: File,
    private val newId: () -> String,
    private val syncDirectory: (Path) -> Unit = ::syncAndroidDirectory,
    private val replace: (Path, Path) -> Unit = { source, target ->
        Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
    }
) {
    constructor(dir: File) : this(dir, { UUID.randomUUID().toString() })

    private val index = dir.toPath().resolve("messages.json")
    private val work = index.resolveSibling(".perch-message-save-v1")
    private val owner = work.resolve(".perch-v1")
    private val stagedIndex = work.resolve("index")
    private val stagedAudio = work.resolve("audio")
    private val proof = work.resolve("recording-id")

    @Synchronized
    internal fun checkedMessages(): List<SavedMessage> = load()

    @Synchronized
    internal fun greeting(id: String): SavedMessage? = try {
        val list = load()
        list.firstOrNull { it.id == id } ?: list.firstOrNull()
    } catch (_: IOException) {
        null
    }

    @Synchronized
    fun all(): List<SavedMessage> = try {
        load()
    } catch (_: IOException) {
        STARTERS
    }

    // Only a confirmed missing index means first use. Never mutate the display fallback.
    private fun load() = if (Files.notExists(index, NOFOLLOW_LINKS)) STARTERS else readIndex(index)

    private fun invalid(): Nothing = throw IOException("Invalid saved message index")

    private fun readBounded(path: Path, limit: Long): ByteArray {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) invalid()
        return FileChannel.open(path).use { channel ->
            val size = channel.size()
            if (size !in 1L..limit) invalid()
            val buffer = ByteBuffer.allocate(size.toInt())
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) <= 0) invalid()
            }
            if (channel.size() != size) invalid()
            buffer.array()
        }
    }

    private fun readIndex(path: Path): List<SavedMessage> {
        val json = readBounded(path, MAX_INDEX_BYTES).decodeToString(throwOnInvalidSequence = true)
        val root = MiniJson.parseObjectStrict(json) ?: invalid()
        val rows = root["messages"] as? List<*> ?: invalid()
        if (root.size != 1 || rows.size > MAX_MESSAGES) invalid()
        val ids = mutableSetOf<String>()
        return rows.map { row ->
            val map = row as? Map<*, *> ?: invalid()
            val id = (map["id"] as? String)?.takeIf(SavedMessage.ID::matches) ?: invalid()
            if (!ids.add(id)) invalid()
            val name = map["name"] as? String ?: invalid()
            if (name.isBlank() || name.length > NAME_LENGTH || name.any { it.isISOControl() }) invalid()
            // Legacy rows may omit seconds. Only explicit null identifies a recording.
            if ("text" !in map || map.keys.any { it !is String || it !in MESSAGE_FIELDS }) invalid()
            val seconds = if ("seconds" in map) (map["seconds"] as? Long ?: invalid()) else 0L
            if (seconds !in 0L..MAX_SECONDS.toLong()) invalid()
            val text = map["text"]?.let {
                if (it !is String || clean(it) != it || seconds != 0L) invalid()
                it
            }
            SavedMessage(id, name, text, seconds.toInt())
        }
    }

    fun find(id: String): SavedMessage? = all().firstOrNull { it.id == id }

    /** Null when the text is empty or too long, or the list is full. */
    @Synchronized
    fun addText(raw: String): SavedMessage? {
        val text = clean(raw) ?: return null
        return add(label(text), text, 0, null)
    }

    /** [audio] must be an MP4 audio file, which is what Android phones record. */
    @Synchronized
    fun addVoice(name: String, audio: ByteArray, seconds: Int): SavedMessage? {
        if (audio.size !in 100..MAX_AUDIO_BYTES || String(audio, 4, 4, Charsets.ISO_8859_1) != "ftyp") return null
        return add(clean(name)?.let(::label) ?: "Voice message", null, seconds.coerceIn(0, MAX_SECONDS), audio)
    }

    // Keep a supplementary character intact at the label boundary.
    private fun label(value: String): String {
        val splitPair = value.getOrNull(NAME_LENGTH)?.isLowSurrogate() == true &&
            value[NAME_LENGTH - 1].isHighSurrogate()
        return value.take(if (splitPair) NAME_LENGTH - 1 else NAME_LENGTH)
    }

    @Synchronized
    fun remove(id: String): Boolean {
        val list = load().also(::recover)
        val message = list.firstOrNull { it.id == id } ?: return false
        save(list - message)
        if (message.isVoice) file(id).delete()
        return true
    }

    /** The recording of a voice message, or null. */
    fun audio(id: String): File? = find(id)?.takeIf { it.isVoice }?.let { file(it.id) }?.takeIf { it.isFile }

    private fun file(id: String) = File(dir, "$id.m4a")

    private fun add(name: String, text: String?, seconds: Int, audio: ByteArray?): SavedMessage? {
        val list = load().also(::recover)
        if (list.size >= MAX_MESSAGES) return null
        val message = SavedMessage(newId(), name, text, seconds)
        if (!SavedMessage.ID.matches(message.id) || list.any { it.id == message.id }) invalid()
        save(list + message, audio)
        return message
    }

    private fun writeNew(path: Path, bytes: ByteArray) {
        FileChannel.open(path, WRITE, CREATE_NEW).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
    }

    /** Both moves stay on the same filesystem. Only the index may replace a file. */
    private fun save(list: List<SavedMessage>, audio: ByteArray? = null) {
        Files.createDirectories(dir.toPath())
        Files.createDirectory(work)
        try {
            Files.createDirectory(owner)
            val json = MiniJson.stringify(mapOf("messages" to list.map { it.toJsonMap() }))
            writeNew(stagedIndex, json.toByteArray())
            if (readIndex(stagedIndex) != list) throw IOException("Message metadata changed during save")
            if (audio != null) {
                val id = list.last().id
                writeNew(stagedAudio, audio)
                writeNew(proof, recordingProof(stagedAudio, id) ?: throw IOException("No recording identity"))
                syncAndroidDirectory(work)
                Files.move(stagedAudio, file(id).toPath())
            }
            replace(stagedIndex, index)
            syncDirectory(dir.toPath())
            // A previous attempt may have created this directory without syncing its parent.
            dir.toPath().toAbsolutePath().normalize().parent?.let(syncDirectory)
        } catch (failure: Exception) {
            // A move can commit and still throw. Only the on-disk state can decide rollback.
            try {
                recover(load())
            } catch (cleanup: IOException) {
                failure.addSuppressed(cleanup)
            }
            if (failure is UnsupportedOperationException) throw IOException("Message storage unavailable", failure)
            throw failure
        }
        clearWork()
    }

    // Bind the ID to the file and its contents. A filesystem can reuse a deleted file's inode.
    private fun recordingProof(path: Path, id: String): ByteArray? {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) !in 100L..MAX_AUDIO_BYTES.toLong()) return null
        val key = if (System.getProperty("java.vm.name") == "Dalvik") {
            try {
                val stat = Os.lstat(path.toString())
                "${stat.st_dev}:${stat.st_ino}"
            } catch (failure: ErrnoException) {
                throw IOException("Cannot identify recording", failure)
            }
        } else {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()?.toString()
                ?: recordingTag(path) ?: return null
        }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("$id:$key:${Files.getLastModifiedTime(path, NOFOLLOW_LINKS)}:".toByteArray())
        return digest.digest(readBounded(path, MAX_AUDIO_BYTES.toLong()))
    }

    // Some Windows JVMs return a null fileKey. Tag only our new file on NTFS.
    private fun recordingTag(path: Path): String? {
        val view = Files.getFileAttributeView(path, UserDefinedFileAttributeView::class.java, NOFOLLOW_LINKS)
            ?: return null
        val name = "perch.recording"
        if (path == stagedAudio) {
            val tag = UUID.randomUUID().toString().toByteArray()
            if (view.write(name, ByteBuffer.wrap(tag)) != tag.size) return null
        }
        if (name !in view.list() || view.size(name) != 36) return null
        val buffer = ByteBuffer.allocate(36)
        if (view.read(name, buffer) != 36) return null
        return buffer.array().decodeToString()
    }

    private fun recover(current: List<SavedMessage>) {
        if (Files.notExists(work, NOFOLLOW_LINKS)) return
        if (!Files.isDirectory(work, NOFOLLOW_LINKS)) throw IOException("Invalid message work directory")
        if (!Files.isDirectory(owner, NOFOLLOW_LINKS)) {
            // Interrupted before claiming the slot or after releasing it. Only remove an empty folder.
            Files.delete(work)
            return
        }
        // A committed move consumes stagedIndex. A failed audio collision leaves stagedAudio.
        if (Files.isRegularFile(stagedIndex, NOFOLLOW_LINKS) && Files.notExists(stagedAudio, NOFOLLOW_LINKS) &&
            Files.isRegularFile(proof, NOFOLLOW_LINKS) && Files.size(proof) == 32L) {
            val pending = try {
                readIndex(stagedIndex).lastOrNull()
            } catch (_: IOException) {
                null // A damaged stage cannot authorize deleting a recording.
            }
            if (pending != null && pending.isVoice && current.none { it.id == pending.id }) {
                val target = file(pending.id).toPath()
                if (readBounded(proof, 32).contentEquals(recordingProof(target, pending.id))) {
                    Files.delete(target)
                }
            }
        }
        clearWork()
    }

    private fun clearWork() {
        Files.deleteIfExists(proof)
        Files.deleteIfExists(stagedAudio)
        Files.deleteIfExists(stagedIndex)
        Files.delete(owner)
        Files.delete(work)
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
        private const val MAX_INDEX_BYTES = 128L * 1024
        private val MESSAGE_FIELDS = setOf("id", "name", "text", "seconds")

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

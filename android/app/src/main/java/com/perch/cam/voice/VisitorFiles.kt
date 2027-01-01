package com.perch.cam.voice

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal object VisitorFiles {
    private val namePattern = Regex("visitor_[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\.m4a")

    fun directory(context: Context): File? = safely {
        val root = context.filesDir ?: return@safely null
        if (!safeDirectory(root)) return@safely null
        val dir = File(root, "visitor_messages")
        dir.takeIf { Files.notExists(it.toPath(), NOFOLLOW_LINKS) || safeDirectory(it) }
    }

    // Start-up and the first reservation may race. Sweep only before this process
    // can own a draft, and never scan permanent visitor recordings or unrelated cache files.
    internal class DraftCache {
        private val prepared = mutableSetOf<File>()

        @Synchronized
        fun prepare(root: File): File? = safely {
            if (!safeDirectory(root)) return@safely null
            val dir = File(root, "perch_voice_drafts")
            if (dir in prepared) return@safely dir
            if (!dir.exists() && !dir.mkdir()) return@safely null
            if (!safeDirectory(dir)) return@safely null
            val stale = dir.listFiles() ?: return@safely null
            for (file in stale) {
                if (namePattern.matches(file.name) && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
                    file.delete()
                }
            }
            prepared.add(dir)
            dir
        }
    }

    private val drafts = DraftCache()

    fun prepareCache(context: Context): File? = safely {
        context.cacheDir?.let { drafts.prepare(it) }
    }

    fun reserveCache(context: Context): Reserved? = prepareCache(context)?.let { reserve(it) }

    /** A path alone does not prove ownership after a cache eviction or replacement. */
    class Reserved private constructor(val file: File, private val identity: Any) {
        fun ownsFile(): Boolean = safely { identity == identityOf(file) } == true

        fun discard() {
            safely { ownsFile() && file.delete() }
        }

        fun readDraft(): ByteArray? = safely {
            if (ownsFile()) file.readBytes() else null
        }

        companion object {
            fun create(file: File): Reserved? {
                if (!namePattern.matches(file.name) || !safeDirectory(file.parentFile ?: return null)) return null
                if (!file.createNewFile()) return null
                var ready = false
                try {
                    val identity = identityOf(file, initialize = true) ?: return null
                    return Reserved(file, identity).also { ready = true }
                } finally {
                    // No caller has received the freshly created file yet.
                    if (!ready && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() == 0L) {
                        file.delete()
                    }
                }
            }

            private fun identityOf(file: File, initialize: Boolean = false): Any? {
                if (!safeDirectory(file.parentFile ?: return null)) return null
                val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (!attrs.isRegularFile) return null
                attrs.fileKey()?.let { return it }
                if (File.separatorChar != '\\') {
                    val stat = android.system.Os.lstat(file.absolutePath)
                    return stat.st_dev to stat.st_ino
                }
                // Windows can reuse creation timestamps on replacement. Use a private
                // file attribute when the filesystem does not provide a stable key.
                val view = Files.getFileAttributeView(
                    file.toPath(), UserDefinedFileAttributeView::class.java, NOFOLLOW_LINKS
                ) ?: return null
                val key = "perch.reservation"
                if (initialize) {
                    val marker = UUID.randomUUID().toString()
                    return marker.takeIf { view.write(key, ByteBuffer.wrap(marker.toByteArray())) == marker.length }
                }
                val bytes = ByteBuffer.allocate(36)
                if (view.read(key, bytes) != bytes.capacity()) return null
                return bytes.array().decodeToString()
            }
        }
    }

    fun reserve(directory: File, nextId: () -> UUID = { UUID.randomUUID() }): Reserved? = safely {
        if (!directory.isAbsolute || Files.isSymbolicLink(directory.toPath())) return@safely null
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) return@safely null
        if (!safeDirectory(directory)) return@safely null
        repeat(8) {
            val file = File(directory, "visitor_${nextId()}.m4a")
            Reserved.create(file)?.let { return@safely it }
        }
        null
    }

    fun resolve(directory: File, timestamp: Long, visitorFileName: String?): File? = safely {
        if (visitorFileName != null && !namePattern.matches(visitorFileName)) return@safely null
        val file = File(directory, visitorFileName ?: "message_$timestamp.m4a")
        file.takeIf {
            safeDirectory(directory) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
        }
    }

    // Android can expose different absolute and canonical paths for the same app root.
    // Resolve only a validated basename below the app directory and reject links at both levels.
    private fun safeDirectory(directory: File) = directory.isAbsolute &&
        Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)

    private inline fun <T> safely(action: () -> T?): T? = try {
        action()
    } catch (_: Exception) {
        null
    }
}

package com.perch.cam.storage

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Only register runs on the caller thread. Retention serializes finish and excludes on IO. */
internal class QuietDiscard(
    private val markerDir: () -> File,
    private val warn: (String) -> Unit,
    private val delete: (File) -> Boolean = File::delete,
    private val quarantineId: () -> UUID = UUID::randomUUID
) {
    private companion object {
        val pending = ConcurrentHashMap.newKeySet<String>()
    }

    fun register(file: File) {
        pending.add(file.absolutePath)
    }

    // Namespace the generated filename by directory. A copy elsewhere is a different orphan.
    fun markerFor(file: File): File {
        val parent = checkNotNull(file.absoluteFile.parent)
        val digest = MessageDigest.getInstance("SHA-256").digest(parent.toByteArray())
        val key = digest.joinToString("") { "%02x".format(it) }
        return File(File(markerDir(), key), file.name)
    }

    fun excludes(file: File): Boolean {
        if (file.absolutePath in pending) return true
        return try {
            val path = markerFor(file).toPath()
            // File.exists() also returns false for access errors. Only absence permits recovery.
            try {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                true
            } catch (_: NoSuchFileException) {
                // Registration can race the disk lookup while retention holds the lock.
                file.absolutePath in pending
            }
        } catch (_: Exception) {
            warn("Could not check quiet segment marker")
            true
        }
    }

    fun finish(file: File) {
        val deleted = try {
            delete(file)
        } catch (_: Exception) {
            false
        }
        if (deleted) {
            pending.remove(file.absolutePath)
            return
        }

        warn("Could not delete quiet segment")
        try {
            val marker = markerFor(file).toPath()
            Files.createDirectories(marker.parent)
            // Exclusive creation leaves an existing marker untouched.
            marker.toFile().createNewFile()
            val attrs = Files.readAttributes(marker, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            check(attrs.isRegularFile && attrs.size() == 0L)
            pending.remove(file.absolutePath)
            return
        } catch (_: Exception) {
            warn("Could not save quiet segment marker")
        }

        // Never retry deletion in a later retention pass. Keep the guard if the file remains.
        try {
            val source = file.toPath()
            Files.move(source, source.resolveSibling("quiet-${quarantineId()}.discard"))
            pending.remove(file.absolutePath)
        } catch (_: Exception) {
            warn("Could not quarantine quiet segment")
        }
    }
}

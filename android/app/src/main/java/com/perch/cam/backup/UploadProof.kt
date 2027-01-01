package com.perch.cam.backup

import java.io.File
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

internal data class UploadProof(val size: Long, val sha256: String) {
    fun verify(id: String?, remoteSize: Long?, remoteHash: String?): String {
        check(!id.isNullOrBlank() && size > 0 && size == remoteSize &&
            sha256.length == 64 && sha256.equals(remoteHash, ignoreCase = true)) {
            "Drive could not verify the recording. The upload will retry."
        }
        return id
    }

    companion object {
        private fun digest() = MessageDigest.getInstance("SHA-256")
        private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

        /** Hash both sides of encryption while streaming. Never trust a reread of a damaged cache file. */
        fun encrypt(file: File, temp: File, length: Long, key: ByteArray): Pair<UploadProof, UploadProof> {
            val plain = digest()
            val encrypted = digest()
            DigestInputStream(file.inputStream(), plain).use { input ->
                DigestOutputStream(temp.outputStream(), encrypted).use { output ->
                    ProtectedClip.encrypt(input, output, length, key)
                }
            }
            return UploadProof(length, plain.hex()) to UploadProof(temp.length(), encrypted.hex())
        }

        fun measure(file: File): UploadProof {
            val hash = digest()
            val buffer = ByteArray(128 * 1024)
            var size = 0L
            DigestInputStream(file.inputStream(), hash).use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                }
            }
            return UploadProof(size, hash.hex())
        }
    }
}

/** Keep the original payload proof even when a retry encrypts with fresh randomness. */
internal data class UploadReceipt(val id: String, val source: UploadProof, val payload: UploadProof) {
    fun encode() = listOf(id, source.size, source.sha256, payload.size, payload.sha256).joinToString("|")
    fun verify(remote: String?, size: Long?, hash: String?): String {
        check(id == remote)
        return payload.verify(remote, size, hash)
    }

    companion object {
        fun decode(raw: String): UploadReceipt {
            val parts = raw.split('|')
            require(parts.size == 5 && parts[0].isNotBlank())
            return UploadReceipt(parts[0], UploadProof(parts[1].toLong(), parts[2]), UploadProof(parts[3].toLong(), parts[4]))
        }
    }
}

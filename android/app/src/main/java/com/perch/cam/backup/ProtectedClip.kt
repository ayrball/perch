package com.perch.cam.backup

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Independent authenticated chunks keep memory bounded even on providers that buffer GCM input. */
internal object ProtectedClip {
    private val magic = "PERCH001".toByteArray(Charsets.US_ASCII)
    private const val CHUNK = 1024 * 1024
    private const val TAG = 16
    private val random = SecureRandom()

    fun newCode(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(random::nextBytes))

    fun decode(code: String): ByteArray {
        val bytes = Base64.getUrlDecoder().decode(code)
        require(bytes.size == 32 && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == code)
        return bytes
    }

    fun encrypt(input: InputStream, output: OutputStream, length: Long, key: ByteArray) {
        val salt = ByteArray(32).also(random::nextBytes)
        DataOutputStream(output).apply {
            write(magic)
            write(salt)
            writeLong(length)
        }
        transform(input, output, length, key, salt, Cipher.ENCRYPT_MODE)
    }

    /** Only publish the destination after this returns successfully. */
    fun decrypt(input: InputStream, output: OutputStream, key: ByteArray) {
        val source = DataInputStream(input)
        require(ByteArray(magic.size).also { source.readFully(it) }.contentEquals(magic))
        val salt = ByteArray(32).also { source.readFully(it) }
        transform(source, output, source.readLong(), key, salt, Cipher.DECRYPT_MODE)
    }

    private fun transform(input: InputStream, output: OutputStream, length: Long,
                          key: ByteArray, salt: ByteArray, mode: Int) {
        require(length > 0 && key.size == 32)
        val fileKey = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            update(magic)
            SecretKeySpec(doFinal(salt), "AES")
        }
        val source = DataInputStream(input)
        val buffer = ByteArray(CHUNK + TAG)
        var offset = 0L
        while (offset < length) {
            val size = minOf(length - offset, CHUNK.toLong()).toInt()
            val count = if (mode == Cipher.ENCRYPT_MODE) size else size + TAG
            source.readFully(buffer, 0, count)
            val nonce = ByteBuffer.allocate(12).putInt(0).putLong(offset).array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode, fileKey, GCMParameterSpec(128, nonce))
            cipher.updateAAD(ByteBuffer.allocate(8).putLong(length).array())
            output.write(cipher.doFinal(buffer, 0, count))
            offset += size
        }
        require(source.read() == -1)
    }
}

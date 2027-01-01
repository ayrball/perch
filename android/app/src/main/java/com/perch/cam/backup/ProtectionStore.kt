package com.perch.cam.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only an explicit disable removes the wrapped key. Read errors must stop uploads. */
internal object ProtectionStore {
    private const val ALIAS = "perch.drive.wrap.v1"
    private const val PROVIDER = "AndroidKeyStore"
    private fun file(context: Context) = File(context.noBackupFilesDir, "drive.key")

    fun enabled(context: Context) = !Files.notExists(file(context).toPath())

    private fun wrappingKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance("AES", PROVIDER).run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    @Synchronized
    fun read(context: Context): ByteArray? {
        if (!enabled(context)) return null
        return unwrap(file(context).readBytes())
    }

    private fun unwrap(blob: ByteArray): ByteArray {
        require(blob.size == 12 + 32 + 16)
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, wrappingKey(false), GCMParameterSpec(128, blob, 0, 12))
            doFinal(blob, 12, blob.size - 12)
        }
    }

    @Synchronized
    fun save(context: Context, code: String?) {
        val target = file(context)
        if (code == null) {
            Files.deleteIfExists(target.toPath())
            return
        }
        val key = ProtectedClip.decode(code)
        try {
            val blob = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, wrappingKey(true))
                iv + doFinal(key)
            }
            check(unwrap(blob).contentEquals(key))
            val temp = File(context.noBackupFilesDir, "drive.key.tmp")
            temp.outputStream().use { it.write(blob); it.fd.sync() }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            key.fill(0)
        }
    }
}

package com.perch.cam.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts the few settings that are secrets (access tokens) before they hit SharedPreferences. */
interface SecretCipher {
    fun encrypt(plain: String): String
    fun decrypt(stored: String): String
    fun isEncrypted(stored: String): Boolean
}

/**
 * AES-256-GCM with a key that never leaves the Android Keystore. A copied or backed-up prefs
 * file is useless without the device's key. Values written by older builds in plaintext are
 * still readable and are re-encrypted on the next save.
 */
class KeystoreSecretCipher : SecretCipher {

    private val tag = "Perch:SecretCipher"

    override fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + b64(cipher.iv) + ":" + b64(ct)
    }

    override fun decrypt(stored: String): String {
        if (!isEncrypted(stored)) return stored // empty, or plaintext from an older build
        return try {
            val (iv, ct) = stored.removePrefix(PREFIX).split(":", limit = 2)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, unb64(iv)))
            String(cipher.doFinal(unb64(ct)), Charsets.UTF_8)
        } catch (e: Exception) {
            // Key gone (app data restored to another device, keystore reset): the token cannot be
            // recovered, so behave as if none was set and let the user generate a new one.
            Log.w(tag, "Could not decrypt a stored secret; treating it as unset", e)
            ""
        }
    }

    override fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "perch_settings_secrets_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFIX = "ks1:"
    }
}

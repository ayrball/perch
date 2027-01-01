package com.perch.cam.away

import com.perch.cam.BuildConfig
import com.perch.cam.control.FamilyCode
import com.perch.cam.data.PerchSettings
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Everything two phones need to find each other through the Perch service, made from the camera's
 * access code. The service only ever gets [auth], from which neither the code nor the other keys
 * can be worked out, so it cannot read or change what it passes on. web-viewer/src/lib/awayKeys.ts
 * does the same; both are tested with service/test-vectors.json.
 */
class AwayKeys(token: String) {

    private val root = hmac(SALT, token.toByteArray(Charsets.UTF_8))
    private fun key(purpose: String) = hmac(root, purpose.toByteArray(Charsets.UTF_8) + 1) // HKDF-SHA256, one block

    private val authKey = key("service")
    private val offerKey = key("offer")
    private val answerKey = key("answer")
    private val helloKey = key("hello")

    /** A family member has an account of their own, so that room can't belong to one account. */
    val shared: Boolean = FamilyCode.isFamily(token)

    /** Lets a phone into the room. */
    val auth: String = hex(authKey)
    /** The address of the room at the service. */
    val room: String = hex(sha256(authKey))

    fun sealOffer(sdp: String, nonce: ByteArray = newNonce()): String = seal(offerKey, "offer|$room", sdp, nonce)
    fun openOffer(sealed: String): String? = open(offerKey, "offer|$room", sealed)

    /** An answer only fits the offer it was made for, so an old one can't be sent again. */
    fun sealAnswer(sdp: String, sealedOffer: String, nonce: ByteArray = newNonce()): String =
        seal(answerKey, answerContext(sealedOffer), sdp, nonce)
    fun openAnswer(sealed: String, sealedOffer: String): String? = open(answerKey, answerContext(sealedOffer), sealed)

    /** Shows that a device knows the access code, without sending it. */
    fun proof(challenge: String): String = hex(hmac(helloKey, challenge.toByteArray(Charsets.UTF_8)))
    fun isProof(proof: String, challenge: String) = MessageDigest.isEqual(proof(challenge).toByteArray(), proof.toByteArray())

    private fun answerContext(sealedOffer: String) = "answer|$room|${hex(sha256(sealedOffer.toByteArray(Charsets.UTF_8)))}"

    private fun seal(key: ByteArray, context: String, text: String, nonce: ByteArray): String {
        val cipher = cipher(Cipher.ENCRYPT_MODE, key, nonce, context)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(nonce + cipher.doFinal(text.toByteArray(Charsets.UTF_8)))
    }

    private fun open(key: ByteArray, context: String, sealed: String): String? = try {
        val bytes = Base64.getUrlDecoder().decode(sealed)
        val cipher = cipher(Cipher.DECRYPT_MODE, key, bytes.copyOf(NONCE_BYTES), context)
        String(cipher.doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES), Charsets.UTF_8)
    } catch (_: Exception) {
        null // not made with this camera's code, or changed on the way
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, context: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(context.toByteArray(Charsets.UTF_8))
        }

    companion object {
        private const val NONCE_BYTES = 12
        private val SALT = "perch away v1".toByteArray()
        private val random = SecureRandom()
        private val CHALLENGE = Regex("[0-9a-f]{32}")

        private fun newNonce() = ByteArray(NONCE_BYTES).also(random::nextBytes)
        fun newChallenge(): String = hex(ByteArray(16).also(random::nextBytes))
        fun isChallenge(text: String) = CHALLENGE.matches(text)

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun hmac(key: ByteArray, data: ByteArray) =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
    }
}

/** The address of a Perch service. */
object ServiceAddress {
    private val HTTPS = Regex("""https://[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(:\d{1,5})?""")
    /** This computer or phone itself, and the computer that runs an Android emulator. */
    private val LOCAL = Regex("""http://(localhost|127\.0\.0\.1|10\.0\.2\.2)(:\d{1,5})?""")

    fun clean(address: String?): String? =
        address?.trim()?.trimEnd('/')?.takeIf { it.length <= 300 && (HTTPS.matches(it) || LOCAL.matches(it)) }
}

/** The service this build of Perch uses. Builds without one work at home only. */
object PerchService {
    val address: String? = ServiceAddress.clean(BuildConfig.PERCH_SERVICE)

    /** Null when the owner of this camera keeps it at home. */
    fun of(settings: PerchSettings): String? = address.takeIf { settings.awayEnabled && settings.controlServerEnabled }
}

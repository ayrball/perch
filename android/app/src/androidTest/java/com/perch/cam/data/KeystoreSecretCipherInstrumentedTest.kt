package com.perch.cam.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs against the phone's real Android Keystore. */
@RunWith(AndroidJUnit4::class)
class KeystoreSecretCipherInstrumentedTest {

    private val cipher = KeystoreSecretCipher()

    @Test
    fun roundTripsAndNeverStoresThePlaintext() {
        val secret = "TESTTOKEN-ünïcode:with:colons"
        val stored = cipher.encrypt(secret)
        assertTrue(cipher.isEncrypted(stored))
        assertFalse(stored.contains("TESTTOKEN"))
        assertEquals(secret, cipher.decrypt(stored))
    }

    @Test
    fun theSameSecretEncryptsDifferentlyEachTime() {
        // A fresh IV per write: two stored copies of one token are not comparable.
        assertNotEquals(cipher.encrypt("same"), cipher.encrypt("same"))
    }

    @Test
    fun emptyAndLegacyPlaintextValuesPassThrough() {
        assertEquals("", cipher.encrypt(""))
        assertEquals("", cipher.decrypt(""))
        assertEquals("old-plain-token", cipher.decrypt("old-plain-token"))
    }

    @Test
    fun aTamperedValueIsTreatedAsUnsetInsteadOfCrashing() {
        val stored = cipher.encrypt("secret")
        val tampered = stored.dropLast(4) + "AAAA"
        assertEquals("", cipher.decrypt(tampered))
        assertEquals("", cipher.decrypt("ks1:garbage"))
    }
}

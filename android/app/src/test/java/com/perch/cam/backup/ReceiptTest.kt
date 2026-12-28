package com.perch.cam.backup

import org.junit.Assert.*
import org.junit.Test

class ReceiptTest {
    @Test fun verifySavedEncryptedPayloadOnRetry() {
        val original = UploadReceipt("file", UploadProof(12, "a".repeat(64)), UploadProof(77, "b".repeat(64)))
        val saved = UploadReceipt.decode(original.encode())
        assertEquals(original, saved)
        assertEquals("file", saved.verify("file", 77, "b".repeat(64)))
        assertTrue(runCatching { saved.verify("file", 77, null) }.isFailure)
        assertTrue(runCatching { saved.verify("file", 77, "a".repeat(64)) }.isFailure)
        assertTrue(runCatching { saved.verify("other", 77, "b".repeat(64)) }.isFailure)
    }
}

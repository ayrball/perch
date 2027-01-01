package com.perch.cam.backup

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class BackupProtectionTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun proofRequiresIdSizeAndExactPayloadHash() {
        val file = folder.newFile()
        file.writeText("abc")
        val proof = UploadProof.measure(file)
        val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals("id", proof.verify("id", 3, expected.uppercase()))
        assertThrows(IllegalStateException::class.java) { proof.verify(" ", 3, expected) }
        assertThrows(IllegalStateException::class.java) { proof.verify("id", null, expected) }
        assertThrows(IllegalStateException::class.java) { proof.verify("id", 2, expected) }
        assertThrows(IllegalStateException::class.java) { proof.verify("id", 3, null) }
        file.writeText("abd")
        assertThrows(IllegalStateException::class.java) { proof.verify("id", 3, UploadProof.measure(file).sha256) }
    }

    private val code = ProtectedClip.newCode()
    private val key = ProtectedClip.decode(code)
    @Test fun encryptedUploadVerifiesCiphertextAndKeepsSourceIntact() {
        val source = folder.newFile().apply { writeText("synthetic recording") }
        val temp = folder.newFile()
        val (plain, payload) = UploadProof.encrypt(source, temp, source.length(), key)
        assertEquals(UploadProof.measure(source), plain)
        assertEquals(UploadProof.measure(temp), payload)
        assertThrows(IllegalStateException::class.java) { payload.verify("id", payload.size, plain.sha256) }
        assertArrayEquals(source.readBytes(), decrypt(temp.readBytes()))
    }

    private fun encrypt(bytes: ByteArray) = ByteArrayOutputStream().apply {
        ProtectedClip.encrypt(bytes.inputStream(), this, bytes.size.toLong(), key)
    }.toByteArray()

    private fun decrypt(bytes: ByteArray, recovery: String = code) = ByteArrayOutputStream().apply {
        ProtectedClip.decrypt(bytes.inputStream(), this, ProtectedClip.decode(recovery))
    }.toByteArray()

    @Test fun recoveryWorksAcrossChunkBoundariesWithOnlyTheCode() {
        for (size in listOf(1, 1048576, 1048577)) {
            val bytes = ByteArray(size) { it.toByte() }
            val encrypted = encrypt(bytes)
            assertFalse(encrypted.contentEquals(encrypt(bytes)))
            assertArrayEquals(bytes, decrypt(encrypted))
        }
    }

    @Test fun rejectWrongCodeTamperingAndIncompleteFiles() {
        val encrypted = encrypt(ByteArray(1048580))
        assertThrows(Exception::class.java) { decrypt(encrypted, ProtectedClip.newCode()) }
        assertThrows(IllegalArgumentException::class.java) { ProtectedClip.decode(code.dropLast(1)) }
        for (index in listOf(0, 10, 47, 48, encrypted.lastIndex)) {
            val changed = encrypted.clone()
            changed[index] = (changed[index].toInt() xor 1).toByte()
            assertThrows(Exception::class.java) { decrypt(changed) }
        }
        assertThrows(Exception::class.java) { decrypt(encrypted.copyOf(encrypted.size - 20)) }
        assertThrows(Exception::class.java) { decrypt(encrypted + byteArrayOf(0)) }
    }

    private val day = 86_400_000L
    private val now = 100 * day
    private val gb = 1L shl 30
    private val old = DriveClip("old", 100, now - 15 * day)
    private val recent = DriveClip("recent", gb, now - 1)
    private val clips = listOf(old, recent, old.copy(id = "protected", mayDelete = false))

    @Test fun quotaUsesOnlyTheShortfallAndHonorsAllLimits() {
        fun plan(days: Int, limit: Int, used: Long, payload: Long = 200) =
            DriveJanitor.quotaPlan(clips, now, days, limit, payload, used, 2 * gb)
        assertEquals(listOf(old), plan(14, 0, 2 * gb - 100))
        assertTrue(plan(14, 0, 2 * gb - 99).isEmpty())
        assertTrue(plan(14, 0, 2 * gb - 200).isEmpty())
        assertTrue(plan(30, 0, 2 * gb - 100).isEmpty())
        assertTrue(plan(0, 0, 2 * gb - 100).isEmpty())
        assertTrue(plan(0, 1, gb, gb + 1).isEmpty())
        assertTrue(plan(0, 1, 2 * gb).isEmpty())
        assertEquals(listOf(old), plan(0, 1, 2 * gb - 100))
    }

    @Test fun recentFilesCountTowardBudgetButAreNeverVictims() {
        assertEquals(listOf(old), DriveJanitor.plan(clips, now, 0, 1))
        assertTrue(DriveJanitor.plan(listOf(recent.copy(sizeBytes = 2 * gb)), now, 0, 1).isEmpty())
        assertTrue(DriveJanitor.plan(clips, now, 0, 1, Long.MAX_VALUE).isEmpty())
    }
}

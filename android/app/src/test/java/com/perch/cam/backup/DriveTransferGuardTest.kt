package com.perch.cam.backup

import com.google.api.client.googleapis.media.MediaHttpUploader
import com.google.api.client.http.GenericUrl
import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.http.LowLevelHttpResponse
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random

class DriveTransferGuardTest {
    @Test fun cancellationDuringSettingsReadStopsTheRequest() {
        val job = Job()
        val guard = DriveTransferGuard(job) {
            job.cancel()
            true
        }
        val failure = runCatching { guard.checkpoint() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    @Test fun staleBeforeInitiationSendsNoRequestOrData() {
        val drive = FakeDrive { error("Unexpected request") }
        val failure = runCatching { drive.upload(DriveTransferGuard(Job()) { false }) }.exceptionOrNull()
        assertTrue(failure is StaleDriveTransferException)
        assertTrue(drive.methods.isEmpty())
        assertEquals(0, drive.sent.size())
        assertTrue(drive.closed)
    }

    @Test fun staleAfterInitiationSendsNoData() {
        var current = true
        val drive = FakeDrive { if (it == 0) current = false }
        val guard = DriveTransferGuard(Job()) { current }
        val failure = runCatching { drive.upload(guard) }.exceptionOrNull()
        assertTrue(failure is StaleDriveTransferException)
        assertEquals(listOf("POST"), drive.methods)
        assertEquals(0, drive.sent.size())
        assertTrue(drive.closed)
    }

    @Test fun staleAfterFirstChunkStopsBeforeSecondChunk() {
        var current = true
        val drive = FakeDrive { if (it == 1) current = false }
        val guard = DriveTransferGuard(Job()) { current }
        val failure = runCatching { drive.upload(guard) }.exceptionOrNull()
        assertTrue(failure is StaleDriveTransferException)
        assertEquals(listOf("POST", "PUT"), drive.methods)
        assertArrayEquals(drive.payload.copyOf(drive.chunk), drive.sent.toByteArray())
        assertTrue(drive.closed)
    }

    @Test fun cancellationAfterFirstChunkPropagates() {
        val job = Job()
        val drive = FakeDrive { if (it == 1) job.cancel() }
        val failure = runCatching { drive.upload(DriveTransferGuard(job) { true }) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(listOf("POST", "PUT"), drive.methods)
        assertArrayEquals(drive.payload.copyOf(drive.chunk), drive.sent.toByteArray())
        assertTrue(drive.closed)
    }

    @Test fun completedResponseRemainsAvailableForVerificationWhenSettingsChange() {
        var current = true
        val drive = FakeDrive { if (it == 2) current = false }
        val guard = DriveTransferGuard(Job()) { current }
        assertEquals(200, drive.upload(guard))
        assertEquals(listOf("POST", "PUT", "PUT"), drive.methods)
        assertArrayEquals(drive.payload, drive.sent.toByteArray())
        assertTrue(drive.closed)
    }

    /** Request zero starts the session. The first PUT acknowledges one full chunk. */
    private class FakeDrive(val onResponse: (Int) -> Unit) : MockHttpTransport() {
        val methods = mutableListOf<String>()
        var closed = false
        val chunk = MediaHttpUploader.MINIMUM_CHUNK_SIZE
        val payload = Random(42).nextBytes(chunk + 8193)
        val sent = ByteArrayOutputStream()

        fun upload(guard: DriveTransferGuard): Int {
            val input = object : ByteArrayInputStream(payload) {
                override fun close() {
                    closed = true
                    super.close()
                }
            }
            return withUploadContent(input, "video/mp4", payload.size.toLong()) { content ->
                val uploader = MediaHttpUploader(content, this, null).setChunkSize(chunk)
                guard.watch(uploader)
                val response = uploader.upload(GenericUrl("https://drive.invalid/upload"))
                try {
                    response.statusCode
                } finally {
                    response.disconnect()
                }
            }
        }

        override fun buildRequest(method: String, url: String): LowLevelHttpRequest =
            object : MockLowLevelHttpRequest(url) {
                override fun execute(): LowLevelHttpResponse {
                    val index = methods.size
                    methods.add(method)
                    if (method == "PUT") streamingContent.writeTo(sent)
                    onResponse(index)
                    return when (index) {
                        0 -> MockLowLevelHttpResponse().setStatusCode(200)
                            .addHeader("Location", "https://drive.invalid/session")
                        1 -> MockLowLevelHttpResponse().setStatusCode(308)
                            .addHeader("Range", "bytes=0-${chunk - 1}")
                        2 -> MockLowLevelHttpResponse().setStatusCode(200)
                        else -> error("Unexpected Drive request")
                    }
                }
            }
    }
}

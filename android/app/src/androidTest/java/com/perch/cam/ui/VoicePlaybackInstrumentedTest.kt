package com.perch.cam.ui

import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.viewer.CameraClient
import com.perch.cam.viewer.PairedCamera
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoicePlaybackInstrumentedTest {
    // Half a second of silence. No microphone, downloaded samples or device volume changes.
    private fun silence(): ByteArray = ByteBuffer.allocate(8044).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray())
        putInt(8036)
        put("WAVEfmt ".toByteArray())
        putInt(16)
        putShort(1)
        putShort(1)
        putInt(8000)
        putInt(16000)
        putShort(2)
        putShort(16)
        put("data".toByteArray())
        putInt(8000)
    }.array()

    @Test fun playsFromMemoryWithoutOverwritingTheDraftOrLeavingAPlaybackFile() =
        runBlocking(Dispatchers.Main.immediate) {
            val player = VoicePlayer()
            val audio = silence()
            val oldCache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.resolve("voice_playing.m4a")
            val before = oldCache.lastModified()
            try {
                withTimeout(10000) {
                    player.play("draft") { audio }
                    while (player.playing != null) delay(20)
                }
                assertArrayEquals(silence(), audio)
                assertEquals(before, oldCache.lastModified())
            } finally {
                player.stop()
            }
        }

    @Test fun sourceHonorsOffsetsAndReleasesItsReferenceWithoutChangingAudio() {
        val audio = byteArrayOf(1, 2, 3, 4)
        val input = VoiceMediaDataSource(audio)
        val out = ByteArray(6)
        assertEquals(4L, input.size)
        assertEquals(2, input.readAt(2L, out, 1, 4))
        assertArrayEquals(byteArrayOf(0, 3, 4, 0, 0, 0), out)
        assertEquals(-1, input.readAt(Long.MAX_VALUE, out, 0, 1))
        assertEquals(0, input.readAt(0, out, 0, 0))
        input.close()
        input.close()
        assertEquals(0L, input.size)
        assertEquals(-1, input.readAt(0, out, 0, 1))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), audio)
    }

    @Test fun stopClosesAStalledVoiceDownload() = runBlocking(Dispatchers.Main.immediate) {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val ready = CompletableDeferred<Unit>()
            val client = CameraClient {
                PairedCamera("cam-1", "Door", server.localPort, "test", listOf("127.0.0.1"))
            }
            val peer = launch(Dispatchers.IO) {
                for (path in listOf("/api/status", "/api/events/1/audio")) {
                    server.accept().use { socket ->
                        socket.soTimeout = 10000
                        val input = socket.getInputStream().bufferedReader()
                        assertTrue(input.readLine().startsWith("GET $path "))
                        while (!input.readLine().isNullOrEmpty()) { /* headers */ }
                        val audio = path.endsWith("/audio")
                        val body = if (audio) "partial" else """{"cameraId":"cam-1","timestamp":123456}"""
                        val length = if (audio) 1024 else body.length
                        val head = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: $length\r\n\r\n"
                        socket.getOutputStream().write((head + body).toByteArray())
                        if (audio) {
                            ready.complete(Unit)
                            assertEquals(-1, input.read())
                        }
                    }
                }
            }
            val player = VoicePlayer()
            val play = launch { player.play("visitor") { client.visitorMessage(1) } }
            withTimeout(6000) {
                ready.await()
                delay(100)
                player.stop()
                play.join()
                peer.join()
            }
            assertTrue(play.isCancelled)
            assertNull(player.playing)
        }
    }

    @Test fun unreadableAudioReleasesThePlayerForTheNextRecording() =
        runBlocking(Dispatchers.Main.immediate) {
            val player = VoicePlayer()
            try {
                withTimeout(15000) {
                    val failure = runCatching {
                        player.play("broken") { ByteArray(512) }
                    }.exceptionOrNull()
                    assertTrue(failure is VoicePlaybackException)
                    assertNull(player.playing)
                    player.play("next") { silence() }
                    assertNull(player.playing)
                }
            } finally {
                player.stop()
            }
        }
}

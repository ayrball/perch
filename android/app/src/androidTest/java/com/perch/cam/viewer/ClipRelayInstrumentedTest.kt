package com.perch.cam.viewer

import android.media.MediaPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.perch.cam.away.AwayKeys
import com.perch.cam.control.ByteRange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

@RunWith(AndroidJUnit4::class)
class ClipRelayInstrumentedTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val token = "relay-test-only"
    private val current = AtomicBoolean(true)
    private val requests = AtomicInteger()
    private val disconnected = CompletableDeferred<Unit>()
    private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
        .callTimeout(4, TimeUnit.SECONDS).build()

    // Two seconds of mono PCM silence. No microphone, playback, files or volume changes.
    private val clip = ByteBuffer.allocate(32_044).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray())
        putInt(32_036)
        put("WAVEfmt ".toByteArray())
        putInt(16)
        putShort(1)
        putShort(1)
        putInt(8_000)
        putInt(16_000)
        putShort(2)
        putShort(16)
        put("data".toByteArray())
        putInt(32_000)
    }.array()

    private fun withCamera(stall: Boolean = false, check: suspend (CameraClient.Playback) -> Unit) = runBlocking {
        withTimeout(15_000) {
            ServerSocket(0, 4, local).use { server ->
                val dns = object : Dns {
                    override fun lookup(hostname: String) = listOf(local)
                }
                val client = CameraClient(lanNetwork = {
                    LanNetwork(SocketFactory.getDefault(), dns, current::get)
                }) { PairedCamera("cam-1", "Door", server.localPort, token, listOf("camera.invalid")) }
                val peer = launch(Dispatchers.IO) {
                    while (isActive) {
                        val socket = try { server.accept() } catch (e: IOException) {
                            if (!server.isClosed) throw e
                            break
                        }
                        socket.use { answer(it, stall) }
                    }
                }
                try {
                    client.status()
                    val playback = requireNotNull(client.playback(42))
                    assertTrue(playback.headers.isEmpty())
                    check(playback)
                } finally {
                    server.close()
                    peer.cancelAndJoin()
                }
            }
        }
    }

    private fun answer(socket: Socket, stall: Boolean) {
        socket.soTimeout = 8_000
        val input = socket.getInputStream().bufferedReader()
        val path = input.readLine().split(' ')[1]
        val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val auth = headers.filter { it.startsWith("Authorization:", true) }
        val output = socket.getOutputStream()
        fun reply(body: ByteArray, status: String = "200 OK", extra: String = "", blocked: Boolean = false) {
            val head = "HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: ${body.size}\r\n$extra\r\n"
            output.write(head.toByteArray())
            output.write(body, 0, if (blocked) 16_384 else body.size)
            output.flush()
            if (blocked) {
                assertEquals(-1, readOrReset { input.read() })
                disconnected.complete(Unit)
            }
        }
        if (path.startsWith("/api/hello?challenge=")) {
            assertTrue(auth.isEmpty())
            val proof = AwayKeys(token).proof(path.substringAfter("challenge="))
            reply("""{"cameraId":"cam-1","proof":"$proof"}""".toByteArray())
            return
        }
        assertEquals(listOf("Authorization: Bearer $token"), auth)
        if (path == "/api/status") {
            reply("""{"cameraId":"cam-1"}""".toByteArray())
            return
        }
        assertEquals("/api/clips/42/video", path)
        requests.incrementAndGet()
        val range = headers.find { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
        val part = (ByteRange.parse(range, clip.size.toLong()) as? ByteRange.Parsed.Part)?.range
        // Even a private upstream response header must never reach the player.
        val extra = "Authorization: Bearer $token\r\n"
        if (part == null || part.length == clip.size.toLong()) reply(clip, extra = extra, blocked = stall)
        else reply(clip.copyOfRange(part.first.toInt(), part.last.toInt() + 1), "206 Partial Content",
            extra + "Content-Range: bytes ${part.first}-${part.last}/${clip.size}\r\n")
    }

    // Cancelling a socket with unread data can reset the peer instead of sending EOF.
    private fun readOrReset(read: () -> Int): Int = try {
        read()
    } catch (e: SocketException) {
        val message = e.message.orEmpty()
        if (!message.contains("Connection reset", ignoreCase = true) && !message.contains("ECONNRESET")) throw e
        -1
    }

    private fun checkLocal(url: String, headers: Map<String, String>) {
        assertEquals("127.0.0.1", URL(url).host)
        assertFalse(url.contains(token))
        assertTrue(headers.isEmpty())
    }

    private fun assertClosed(url: String) {
        assertTrue(runCatching { Socket(local, URL(url).port).use {} }.exceptionOrNull() is IOException)
    }

    @Test fun seeksStayPrivateAndAnExpiredRouteCannotServeAnotherRange() = withCamera { playback ->
        lateinit var source: String
        playback.withSource { url, headers ->
            source = url
            checkLocal(url, headers)
            val request = Request.Builder().url(url).header("Range", "bytes=28-127").build()
            http.newCall(request).execute().use { response ->
                assertEquals(206, response.code)
                assertEquals("bytes 28-127/32044", response.header("Content-Range"))
                assertNull(response.header("Authorization"))
                assertArrayEquals(clip.copyOfRange(28, 128), response.body!!.bytes())
            }
            current.set(false)
            assertFalse(playback.current())
            assertTrue(runCatching { http.newCall(request).execute().use {} }.exceptionOrNull() is IOException)
            assertEquals(1, requests.get())
        }
        assertClosed(source)
    }

    @Test fun mediaPlayerPreparesGeneratedSilenceWithoutStarting() = withCamera { playback ->
        playback.withSource { url, headers ->
            checkLocal(url, headers)
            val player = MediaPlayer()
            val ready = CompletableDeferred<Int>()
            try {
                player.setOnPreparedListener { ready.complete(it.duration) }
                player.setOnErrorListener { _, what, extra ->
                    ready.completeExceptionally(IOException("Prepare failed ($what, $extra)"))
                    true
                }
                player.setDataSource(url)
                player.prepareAsync()
                assertTrue(ready.await() in 1_900..2_100)
                assertFalse(player.isPlaying)
                assertTrue(requests.get() > 0)
            } finally {
                player.release()
            }
        }
    }

    @Test fun cancellationInterruptsBlockedCameraAndPlayerReads() = withCamera(stall = true) { playback ->
        coroutineScope {
            val opened = CompletableDeferred<String>()
            val playing = launch {
                playback.withSource { url, _ ->
                    opened.complete(url)
                    awaitCancellation()
                }
            }
            val url = opened.await()
            Socket(local, URL(url).port).use { player ->
                player.soTimeout = 5_000
                player.getOutputStream().write("GET ${URL(url).path} HTTP/1.1\r\n\r\n".toByteArray())
                val input = DataInputStream(player.getInputStream())
                // Wait for clip bytes, not just headers. The camera withholds the rest.
                val partial = ByteArray(8_192)
                input.readFully(partial)
                assertEquals('H'.code.toByte(), partial.first())
                assertTrue(playing.isActive)
                assertFalse(disconnected.isCompleted)
                withTimeout(3_000) {
                    playing.cancelAndJoin()
                    disconnected.await()
                }
                assertTrue(playing.isCancelled)
                // Count buffered bytes even if the final read reports a reset.
                var received = partial.size
                while (received < clip.size) {
                    val count = readOrReset { input.read(partial) }
                    if (count == -1) break
                    received += count
                }
                assertTrue(received < clip.size)
            }
            assertClosed(url)
        }
    }
}

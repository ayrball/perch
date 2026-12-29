package com.perch.cam.viewer

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SnapshotInstrumentedTest {
    private fun image(w: Int, h: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG): ByteArray {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        return try {
            val output = ByteArrayOutputStream()
            check(bitmap.compress(format, 85, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun scalesBothOrientationsAndNeverEnlargesSmallPictures() {
        for ((width, height) in listOf(1921 to 1081, 257 to 4095, 64 to 29)) {
            val jpeg = image(width, height)
            for (edge in listOf(720, 960)) {
                val bitmap = requireNotNull(SnapshotDecoder.decode(jpeg, edge))
                try {
                    assertTrue(bitmap.width in 1..minOf(width, edge))
                    assertTrue(bitmap.height in 1..minOf(height, edge))
                    assertEquals(width > height, bitmap.width > bitmap.height)
                    if (width <= edge && height <= edge) {
                        assertEquals(width, bitmap.width)
                        assertEquals(height, bitmap.height)
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }

    @Test fun rejectsForeignFormatsAndInvalidOrExtremeDimensions() {
        assertNull(SnapshotDecoder.decode(byteArrayOf(1, 2, 3), 720))
        assertNull(SnapshotDecoder.decode(image(12, 24, Bitmap.CompressFormat.PNG), 720))
        assertNull(SnapshotDecoder.decode(image(32, 8193), 960))
        val jpeg = image(320, 180)
        assertNull(SnapshotDecoder.decode(jpeg.copyOf(jpeg.size - 2), 720))
    }

    @Test fun aStalledCameraLeavesSpaceForAnotherAndReleasesItsQueueOnTimeout() = runBlocking {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 12000
            fun camera(id: String) = CameraClient {
                PairedCamera(id, "Door", server.localPort, "test", listOf("127.0.0.1"))
            }
            val slow = camera("slow")
            val sameCameraAlerts = camera("slow")
            val fast = camera("fast")
            val blocked = CompletableDeferred<Unit>()
            val jpeg = image(64, 64)
            val peer = launch(Dispatchers.IO) {
                fun reply(path: String, data: ByteArray) {
                    server.accept().use { socket ->
                        socket.soTimeout = 10000
                        val reader = socket.getInputStream().bufferedReader()
                        assertTrue(reader.readLine().startsWith("GET /api/$path "))
                        while (!reader.readLine().isNullOrEmpty()) { /* headers */ }
                        val head = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${data.size}\r\n\r\n"
                        socket.getOutputStream().apply { write(head.toByteArray()); write(data) }
                    }
                }
                for (id in listOf("slow", "slow", "fast")) reply("status", """{"cameraId":"$id"}""".toByteArray())
                server.accept().use { stalled ->
                    stalled.soTimeout = 10000
                    val reader = stalled.getInputStream().bufferedReader()
                    assertTrue(reader.readLine().startsWith("GET /api/events/1/snapshot "))
                    while (!reader.readLine().isNullOrEmpty()) { /* headers */ }
                    blocked.complete(Unit)
                    reply("events/3/snapshot", jpeg)
                    assertEquals(-1, reader.read())
                    reply("events/2/snapshot", jpeg)
                }
            }
            withTimeout(15000) {
                slow.status()
                sameCameraAlerts.status()
                fast.status()
                val stalled = async { slow.snapshotBitmap(1, 720) }
                blocked.await()
                val queued = async { sameCameraAlerts.snapshotBitmap(2, 960) }
                kotlinx.coroutines.delay(150)
                requireNotNull(fast.snapshotBitmap(3, 960)).recycle()
                assertFalse(stalled.isCompleted)
                assertNull(stalled.await())
                requireNotNull(queued.await()).recycle()
                peer.join()
            }
        }
    }

    @Test fun twoDownloadsShareCapacityAndCancellingOneLetsTheNextThrough() = runBlocking {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            fun client(id: Int) = CameraClient {
                PairedCamera("cam-$id", "Door", server.localPort, "test", listOf("127.0.0.1"))
            }
            val bothBusy = CompletableDeferred<Unit>()
            val queued = CompletableDeferred<Unit>()
            val checked = CompletableDeferred<Unit>()
            val done = CompletableDeferred<Unit>()
            val jpeg = image(320, 180)
            val peer = launch(Dispatchers.IO) {
                fun accept() = server.accept().also { socket ->
                    socket.soTimeout = 10000
                    val input = socket.getInputStream().bufferedReader()
                    val line = input.readLine()
                    assertTrue(line.startsWith("GET /api/"))
                    while (!input.readLine().isNullOrEmpty()) { /* headers */ }
                }
                fun send(data: ByteArray) {
                    accept().use { socket ->
                        val head = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${data.size}\r\n\r\n"
                        socket.getOutputStream().apply { write(head.toByteArray()); write(data) }
                    }
                }
                for (id in 1..3) send("""{"cameraId":"cam-$id","timestamp":123456}""".toByteArray())
                accept().use {
                    accept().use {
                        bothBusy.complete(Unit)
                        queued.await()
                        server.soTimeout = 350
                        try {
                            server.accept().use { fail("A third snapshot started before a permit was free") }
                        } catch (_: SocketTimeoutException) {
                            checked.complete(Unit)
                        }
                        server.soTimeout = 8000
                        send(jpeg)
                        done.await()
                    }
                }
            }
            withTimeout(12000) {
                val clients = (1..3).map { client(it).also { cam -> cam.status() } }
                val first = launch { clients[0].snapshotBitmap(1, 720) }
                val second = launch { clients[1].snapshotBitmap(2, 720) }
                bothBusy.await()
                val third = async(start = CoroutineStart.UNDISPATCHED) { clients[2].snapshotBitmap(3, 960) }
                queued.complete(Unit)
                checked.await()
                first.cancelAndJoin()
                val result = requireNotNull(third.await())
                assertEquals(320, result.width)
                result.recycle()
                second.cancelAndJoin()
                done.complete(Unit)
                peer.join()
            }
        }
    }
}

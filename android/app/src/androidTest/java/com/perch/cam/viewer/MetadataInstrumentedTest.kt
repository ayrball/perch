package com.perch.cam.viewer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

class MetadataInstrumentedTest {
    private val localhost = InetAddress.getByName("127.0.0.1")
    private val status = """{"cameraId":"cam-1","timestamp":123456}"""
    private fun client(server: ServerSocket) = CameraClient {
        PairedCamera("cam-1", "Door", server.localPort, "test", listOf("127.0.0.1"))
    }

    private fun Socket.answer(path: String, fields: String, body: String = "") {
        soTimeout = 18000
        val input = getInputStream().bufferedReader()
        assertTrue(input.readLine().startsWith("GET /api/$path "))
        while (!input.readLine().isNullOrEmpty()) { /* headers */ }
        getOutputStream().write("HTTP/1.1 200 OK\r\nConnection: close\r\n$fields\r\n\r\n$body".toByteArray())
    }

    private fun ServerSocket.healthy() {
        accept().use { it.answer("status", "Content-Length: ${status.length}", status) }
    }

    @Test fun slowStatusExpiresWhileAnAlertStreamRemainsUsable() = runBlocking {
        ServerSocket(0, 4, localhost).use { server ->
            server.soTimeout = 20000
            val listening = CompletableDeferred<Unit>()
            val failed = CompletableDeferred<Unit>()
            val received = CompletableDeferred<Long>()
            val peer = launch(Dispatchers.IO) {
                server.healthy()
                server.accept().use { stream ->
                    stream.answer("events/stream", "Content-Type: text/event-stream", ":\n\n")
                    server.accept().use { slow ->
                        slow.answer("status", "Content-Length: 100", "{")
                        // Keep the socket active past the normal idle timeout.
                        for (n in 1..18) {
                            delay(1000)
                            if (failed.isCompleted) break
                            try {
                                slow.getOutputStream().write(32)
                            } catch (_: IOException) {
                                break
                            }
                        }
                    }
                    failed.await()
                    val event = """{"type":"MOTION","id":7,"timestamp":123457}"""
                    stream.getOutputStream().write("data: $event\n\n".toByteArray())
                }
                server.healthy()
            }
            withTimeout(25000) {
                val listener = launch {
                    client(server).watchEvents({ listening.complete(Unit) }, { received.complete(it.id) })
                }
                listening.await()
                val viewer = client(server)
                val started = System.nanoTime()
                val failure = runCatching { withTimeout(17000) { viewer.status() } }.exceptionOrNull()
                failed.complete(Unit)
                assertTrue(failure is IOException)
                assertTrue(System.nanoTime() - started >= 10_000_000_000L)
                assertEquals(7L, received.await())
                assertEquals("cam-1", viewer.status().cameraId)
                listener.join()
                peer.join()
            }
        }
    }

    @Test fun privateFlagStaysWithItsOwnClipAcrossPages() = runBlocking {
        ServerSocket(0, 2, localhost).use { server ->
            server.soTimeout = 10000
            val peer = launch(Dispatchers.IO) {
                server.healthy()
                for (id in 2 downTo 1) {
                    val flag = if (id == 2) """"privateLocal":true,""" else ""
                    val next = if (id == 2) "2" else "null"
                    val body = """{"items":[{$flag"clipState":"ready","clipId":$id,"clipStart":1000,
                        "clipSeconds":5,"clipBytes":700,"recovered":true,"clipBackedUp":false,
                        "driveFileId":null}],"nextBefore":$next}"""
                    val cursor = if (id == 2) "" else "&before=2"
                    server.accept().use {
                        it.answer("recordings?limit=50$cursor", "Content-Length: ${body.length}", body)
                    }
                }
            }
            withTimeout(10000) {
                val viewer = client(server)
                val first = viewer.recordings()
                assertTrue(first.items.single().privateLocal)
                val second = viewer.recordings(first.nextBefore)
                assertFalse(second.items.single().privateLocal)
                assertTrue(second.items.single().recovered)
                peer.join()
            }
        }
    }

    @Test fun excessiveStatusLengthIsRejectedBeforeWaitingForPayload() = runBlocking {
        ServerSocket(0, 2, localhost).use { server ->
            server.soTimeout = 10000
            val peer = launch(Dispatchers.IO) {
                server.accept().use {
                    it.answer("status", "Content-Length: 131073")
                    assertEquals(-1, it.getInputStream().read())
                }
                server.healthy()
            }
            withTimeout(6000) {
                val viewer = client(server)
                val failure = runCatching { viewer.status() }.exceptionOrNull()
                assertTrue(failure is IOException)
                assertEquals("cam-1", viewer.status().cameraId)
                peer.join()
            }
        }
    }
}

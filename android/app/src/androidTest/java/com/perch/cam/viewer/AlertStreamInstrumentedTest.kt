package com.perch.cam.viewer

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket

@RunWith(AndroidJUnit4::class)
class AlertStreamInstrumentedTest {
    @Test fun changingNetworkClosesTheSilentStreamOnAndroid() = runBlocking {
        val localhost = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 2, localhost).use { server ->
            server.soTimeout = 10_000
            val opened = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val network = AlertNetwork("home")
            val client = CameraClient {
                PairedCamera("cam-1", "Door", server.localPort, "test", listOf("127.0.0.1"))
            }
            val peer = launch(Dispatchers.IO) {
                for (path in listOf("/api/status", "/api/events/stream")) {
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val input = socket.getInputStream().bufferedReader()
                        assertTrue(input.readLine().startsWith("GET $path "))
                        while (!input.readLine().isNullOrEmpty()) { /* consume headers */ }
                        val body = """{"cameraId":"cam-1","timestamp":123456}"""
                        val response = if (path.endsWith("/status")) {
                            "Content-Length: ${body.length}\r\n\r\n$body"
                        } else {
                            "Content-Type: text/event-stream\r\n\r\n"
                        }
                        val head = "HTTP/1.1 200 OK\r\nConnection: close\r\n"
                        socket.getOutputStream().write((head + response).toByteArray())
                        if (path.endsWith("/stream")) {
                            assertEquals(-1, input.read())
                            closed.complete(Unit)
                        }
                    }
                }
            }
            withTimeout(7_000) {
                val reader = launch {
                    network.watch(network.generation) {
                        client.watchEvents(onOpen = {
                            assertEquals(123456L, it)
                            opened.complete(Unit)
                        }, onEvent = { error("unexpected event") })
                    }
                }
                opened.await()
                delay(100)
                network.available("cell")
                closed.await()
                reader.join()
                peer.join()
                assertTrue(!reader.isCancelled)
            }
        }
    }
}

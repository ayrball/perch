package com.perch.cam.viewer

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

@RunWith(AndroidJUnit4::class)
class AlertStreamInstrumentedTest {
    @Test fun incompleteAndOverlongAlertsAreDiscardedAndTheNextConnectionWorks() = runBlocking {
        val local = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 4, local).use { server ->
            server.soTimeout = 10000
            val client = CameraClient {
                PairedCamera("cam-1", "Door", server.localPort, "test", listOf("127.0.0.1"))
            }
            fun data(id: Int) = """data: {"type":"MOTION","id":$id,"timestamp":123456,"title":"Private test"}"""
            val peer = launch(Dispatchers.IO) {
                for (round in 1..8) {
                    for (path in listOf("status", "events/stream")) {
                        server.accept().use { socket ->
                            socket.soTimeout = 10000
                            val input = socket.getInputStream().bufferedReader()
                            assertTrue(input.readLine().startsWith("GET /api/$path "))
                            while (!input.readLine().isNullOrEmpty()) { /* headers */ }
                            val output = socket.getOutputStream()
                            output.write("HTTP/1.1 200 OK\r\nConnection: close\r\n".toByteArray())
                            if (path == "status") {
                                val status = """{"cameraId":"cam-1","timestamp":123456}"""
                                output.write("Content-Length: ${status.length}\r\n\r\n$status".toByteArray())
                            } else {
                                val streamHeader = "Content-Type: text/event-stream\r\n\r\n".toByteArray()
                                if (round != 3) output.write(streamHeader)
                                when (round) {
                                    1 -> output.write((":\n\n" + data(1) + "\n\n" + data(2)).toByteArray())
                                    2 -> {
                                        // Keep the socket open. The viewer must leave without waiting for EOF.
                                        output.write(data(3).padEnd(65538).toByteArray())
                                        output.flush()
                                        assertEquals(-1, input.read())
                                    }
                                    3 -> {
                                        val reply = java.io.ByteArrayOutputStream()
                                        reply.write("Content-Encoding: gzip\r\n".toByteArray())
                                        reply.write(streamHeader)
                                        java.util.zip.GZIPOutputStream(reply).use {
                                            it.write((data(6) + "\n\n").toByteArray())
                                        }
                                        output.write(reply.toByteArray())
                                    }
                                    4 -> Unit // HTTP success with immediate EOF.
                                    5 -> output.write("\n\ndata: {}\n\n".toByteArray())
                                    8 -> output.write(("\n".repeat(5) + data(8) + "\n\n").toByteArray())
                                    6 -> output.write((data(7) + "\n\n:\n\n").toByteArray())
                                    else -> output.write((":\r\n\r\n" + data(4) + "\r\n\r\n" + data(5) + "\n\n").toByteArray())
                                }
                            }
                        }
                    }
                }
            }
            val ids = mutableListOf<Long>()
            withTimeout(9000) {
                for (round in 1..8) {
                    var opened = false
                    val healthyAt = mutableListOf<Int>()
                    val failure = runCatching {
                        client.watchEvents(
                            onOpen = { opened = true; assertEquals(123456L, it) },
                            onEvent = { ids.add(it.id) },
                            onHealthy = { healthyAt.add(ids.size) }
                        )
                    }.exceptionOrNull()
                    assertEquals(round != 3, opened)
                    if (round == 2 || round == 3 || round == 8) assertTrue(failure is IOException)
                    if (round in 4..7) assertEquals(null, failure)
                    // A heartbeat can confirm the stream before any event. Otherwise delivery must finish first.
                    val expected = when (round) {
                        1 -> listOf(0)
                        6, 7 -> listOf(2)
                        else -> emptyList()
                    }
                    assertEquals("round $round", expected, healthyAt)
                    if (failure != null) {
                        assertTrue(failure is IOException)
                        assertTrue(!failure.stackTraceToString().contains("Private test"))
                    }
                }
                peer.join()
            }
            assertEquals(listOf(1L, 7L, 4L, 5L), ids)
        }
    }

    @Test fun slowPartialLineCancelsTheCallButEventHandlingDoesNot() = runBlocking {
        val local = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 2, local).use { server ->
            server.soTimeout = 9000
            val started = CompletableDeferred<Unit>()
            val peer = launch(Dispatchers.IO) {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { /* headers */ }
                    val output = socket.getOutputStream()
                    output.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n:\n".toByteArray())
                    started.await()
                    try {
                        repeat(40) {
                            output.write(32)
                            output.flush()
                            delay(100)
                        }
                    } catch (_: IOException) { /* The reader closes the connection. */ }
                }
            }
            val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/").build()
            val call = OkHttpClient().newCall(request)
            val reader = launch(Dispatchers.IO) {
                call.execute().use { response ->
                    val lines = EventLineReader(requireNotNull(response.body).source(), call::cancel, 1000)
                    assertEquals(":", lines.readLine())
                    delay(1300)
                    assertTrue(!call.isCanceled())
                    started.complete(Unit)
                    val failure = runCatching { lines.readLine() }.exceptionOrNull()
                    assertTrue(failure is IOException)
                    assertTrue(call.isCanceled())
                }
            }
            withTimeout(8000) { reader.join(); peer.join() }
        }
    }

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

package com.perch.cam.viewer

import com.perch.cam.control.ControlApi
import com.perch.cam.control.ControlServer
import com.perch.cam.control.FakeBackend
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.ViewerAlerts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.InetAddress

class AlertNetworkTest {
    private val network = AlertNetwork("wifi")

    @Test fun duplicateAvailabilityAndLateLossDoNotRestartAnActiveConnection() {
        val original = network.generation
        network.available("wifi")
        network.lost("cell")
        assertEquals(original, network.generation)
        network.available("cell")
        val mobile = network.generation
        assertTrue(mobile != original)
        network.lost("wifi")
        network.available("cell")
        assertEquals(mobile, network.generation)
        network.lost("cell")
        val offline = network.generation
        assertTrue(offline != mobile)
        network.lost("cell")
        assertEquals(offline, network.generation)
    }

    @Test fun rapidReturnToWifiInvalidatesTheOldAttempt() = runBlocking {
        val before = network.generation
        network.available("cell")
        network.available("wifi")
        assertTrue(network.generation != before)
        withTimeout(2_000) {
            network.watch(before) { error("obsolete stream started") }
        }
    }

    @Test fun lossWaitsForOldReaderCleanupBeforeReturning() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var closed = false
        val job = launch {
            network.watch(network.generation) {
                started.complete(Unit)
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) {
                        delay(20)
                        closed = true
                    }
                }
            }
            assertTrue(closed)
        }
        withTimeout(2_000) {
            started.await()
            network.lost("wifi")
            job.join()
        }
        assertFalse(job.isCancelled)
    }

    @Test fun cancellationByOwnerDoesNotBecomeARetry() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var returned = false
        val job = launch {
            network.watch(network.generation) {
                started.complete(Unit)
                awaitCancellation()
            }
            returned = true
        }
        withTimeout(2_000) {
            started.await()
            job.cancelAndJoin()
        }
        assertFalse(returned)
    }

    @Test fun normalStreamErrorsRemainVisibleToTheRetryLoop() = runBlocking {
        val failure = runCatching {
            network.watch(network.generation) { throw IOException("offline") }
        }.exceptionOrNull()
        assertEquals("offline", failure?.message)
    }

    @Test fun silentStatusDoesNotDelayNetworkChange() = checkSilentRequest("/api/status")
    @Test fun silentHistoryDoesNotDelayNetworkChange() = checkSilentRequest("/api/events?")
    @Test fun silentSnapshotDoesNotDelayNetworkChange() = checkSilentRequest("/api/events/4/snapshot")
    @Test fun silentProofDoesNotDelayNetworkChange() = checkSilentRequest("/api/hello?")

    private fun checkSilentRequest(path: String) = runBlocking {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val waiting = CompletableDeferred<Unit>()
            val peer = launch(Dispatchers.IO) {
                val paths = if (path == "/api/status" || path.startsWith("/api/hello")) listOf(path)
                    else listOf("/api/status", path)
                for (expected in paths) {
                    server.accept().use { socket ->
                        socket.soTimeout = 6_000
                        val input = socket.getInputStream().bufferedReader()
                        assertTrue(input.readLine().startsWith("GET $expected"))
                        while (!input.readLine().isNullOrEmpty()) { /* headers */ }
                        if (expected == path) {
                            waiting.complete(Unit)
                            assertEquals(-1, input.read())
                        } else {
                            val body = """{"cameraId":"cam-1"}"""
                            val headers = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n"
                            socket.getOutputStream().write((headers + body).toByteArray())
                        }
                    }
                }
            }
            val client = CameraClient {
                PairedCamera("cam-1", "Door", server.localPort, "test", listOf("127.0.0.1"),
                    service = if (path.startsWith("/api/hello")) "https://example.invalid" else null)
            }
            withTimeout(4_000) {
                val task = launch {
                    network.watch(network.generation) {
                        when (path) {
                            "/api/events?" -> client.events(1, 100)
                            "/api/events/4/snapshot" -> client.snapshot(4)
                            else -> client.status()
                        }
                    }
                }
                waiting.await()
                network.lost("wifi")
                task.join()
                peer.join()
                assertFalse(task.isCancelled)
            }
        }
    }

    @Test fun routeResetForgetsThePreviousNetworkAddress() = runBlocking {
        val fake = FakeBackend()
        val port = ServerSocket(0).use { it.localPort }
        val server = ControlServer(ControlApi(fake) { "viewer-test" }, port)
        assertTrue(server.start())
        try {
            val client = CameraClient { PairedCamera("cam-1", "Door", port, "viewer-test", listOf("127.0.0.1")) }
            val original = client.prepareAlertRoute(network)
            client.status()
            network.available("wifi")
            assertEquals(original, client.prepareAlertRoute(network))
            assertTrue(client.url("/api/status") != null)
            network.available("cell")
            network.lost("wifi")
            assertTrue(original != client.prepareAlertRoute(network))
            assertTrue(client.url("/api/status") == null)
            assertEquals("cam-1", client.status().cameraId)
        } finally {
            server.stop()
        }
    }

    @Test fun networkChangeReleasesSilentReaderAndCatchUpReportsMissedMotionOnce() = runBlocking {
        val fake = FakeBackend()
        val now = fake.status().timestamp
        fake.eventList = emptyList()
        val port = ServerSocket(0).use { it.localPort }
        val connected = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = ControlServer(ControlApi(fake) { if (connected.get()) "viewer-test" else "rotated" }, port)
        fun disconnectViewer() {
            // A code update now drops only sessions that lost access.
            connected.set(false)
            try { server.dropViewers() } finally { connected.set(true) }
        }
        assertTrue(server.start())
        val client = CameraClient { PairedCamera("cam-1", "Porch", port, "viewer-test", listOf("127.0.0.1")) }
        val notices = mutableListOf<Long>()
        var seen = -1L
        val delivery = AlertDelivery({ seen }, { seen = it }, { ViewerAlerts.ALL }) { event, _, _ ->
            notices.add(event.id)
        }
        val ready = CompletableDeferred<Unit>()
        // Bound failures even if a future reader fails to cancel its blocking read.
        val guard = launch(Dispatchers.IO) {
            delay(10_000)
            server.stop()
        }
        try {
            withTimeout(6_000) {
                val reader = launch {
                    network.watch(network.generation) {
                        client.watchEvents(onOpen = {
                            delivery.catchUp(it, client::events)
                            ready.complete(Unit)
                        }, onEvent = { delivery.live(it) })
                    }
                }
                ready.await()
                delay(100) // allow the consumer to block on the silent stream
                network.available("cell")
                reader.join()
                assertFalse(reader.isCancelled)
                fake.eventList = listOf(AlertEvent(1, AlertType.MOTION, "Motion", "", now - 50))
                repeat(2) {
                    network.watch(network.generation) {
                        client.watchEvents(onOpen = {
                            delivery.catchUp(it, client::events)
                            disconnectViewer()
                        }, onEvent = { delivery.live(it) })
                    }
                }
            }
            assertEquals(listOf(1L), notices)
            assertEquals(1L, seen)
        } finally {
            guard.cancelAndJoin()
            server.stop()
        }
    }
}

package com.perch.cam.control

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class EventStreamsTest {
    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    private val streams = EventStreams(maxClients = 2, heartbeatMs = 100)

    @After
    fun close() {
        streams.closeAll()
        server.close()
    }

    /** A viewer that is connected and has read the first line. */
    private fun viewer(): BufferedReader {
        val viewer = Socket(server.inetAddress, server.localPort).apply { soTimeout = 5_000 }
        streams.prepare(server.accept(), "owner").open("hello\n".toByteArray())
        return viewer.getInputStream().bufferedReader().also { assertEquals("hello", it.readLine()) }
    }

    private fun BufferedReader.nextData(): String? {
        while (true) {
            val line = readLine() ?: return null
            if (line.startsWith("data: ")) return line.removePrefix("data: ")
        }
    }

    @Test
    fun everyViewerGetsEveryEvent() {
        val viewers = listOf(viewer(), viewer())
        streams.send("1")
        streams.send("2")
        for (v in viewers) assertEquals(listOf("1", "2"), listOf(v.nextData(), v.nextData()))
    }

    @Test
    fun aQuietStreamShowsThatItWorks() = assertEquals(":", viewer().readLine())

    @Test
    fun theOldestMakesPlaceForANewOne() {
        val oldest = viewer()
        val second = viewer()
        val newest = viewer()
        streams.send("news")
        assertEquals("news", second.nextData())
        assertEquals("news", newest.nextData())
        assertNull(runCatching { oldest.nextData() }.getOrNull())
        assertEquals(2, streams.count)
    }

    @Test
    fun cancelledHandoffDoesNotDisplaceAnActiveViewer() {
        val first = viewer()
        val second = viewer()
        val cancelled = Socket().apply { close() }
        streams.prepare(cancelled, "cancelled").open(byteArrayOf())
        streams.send("still connected")
        assertEquals("still connected", first.nextData())
        assertEquals("still connected", second.nextData())
        assertEquals(2, streams.count)
    }

    @Test
    fun revocationCancelsOnlyTheUnauthorizedPendingHandoff() {
        val owner = viewer()
        Socket(server.inetAddress, server.localPort).use { peer ->
            peer.soTimeout = 5_000
            val sibling = streams.prepare(server.accept(), "sibling")
            val revoked = Socket()
            val pending = streams.prepare(revoked, "revoked")
            streams.cancelUnauthorized { it != "revoked" }.forEach { it.close() }

            sibling.open("hello\n".toByteArray())
            pending.open(byteArrayOf())
            assertTrue(revoked.isClosed)
            streams.send("news")
            assertEquals("news", owner.nextData())
            assertEquals("news", peer.getInputStream().bufferedReader().nextData())
        }
    }

    @Test(timeout = 20_000)
    fun handoffDuringAuthorizationCheckCannotEvictAnAuthorizedViewer() {
        val first = viewer()
        val second = viewer()
        val pending = streams.prepare(Socket(), "revoked")
        val started = CountDownLatch(1)
        val opener = thread(start = false, isDaemon = true) {
            started.countDown()
            pending.open(byteArrayOf())
        }

        val cancelled = streams.cancelUnauthorized { authorization ->
            if (authorization == "revoked") {
                opener.start()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                // With the lock, open blocks. Without it, open can finish and evict the first viewer.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (opener.isAlive && opener.state != Thread.State.BLOCKED) {
                    assertTrue("Timed out waiting for open", System.nanoTime() - deadline < 0)
                    Thread.yield()
                }
            }
            authorization == "owner"
        }
        opener.join(5_000)
        assertTrue("Open did not finish", !opener.isAlive)
        assertEquals(listOf(pending), cancelled)
        cancelled.forEach { it.close() }
        assertEquals(2, streams.count)
        streams.send("news")
        assertEquals("news", first.nextData())
        assertEquals("news", second.nextData())
    }

    @Test
    fun handoffDuringSocketCloseCannotEvictAViewerOrLeaveAClosedSlot() {
        val first = viewer()
        val second = viewer()
        lateinit var pending: EventStreams.Client
        val socket = object : Socket() {
            override fun close() {
                // Run the handoff while close is in progress and isClosed is still false.
                pending.open(byteArrayOf())
                super.close()
            }
        }
        pending = streams.prepare(socket, "revoked")
        pending.close()
        streams.send("news")
        assertEquals("news", first.nextData())
        assertEquals("news", second.nextData())
        assertEquals(2, streams.count)
    }

    @Test
    fun shutdownCancelsPendingHandoffs() {
        val socket = Socket()
        val pending = streams.prepare(socket, "owner")
        streams.closeAll()
        pending.open(byteArrayOf())
        assertTrue(socket.isClosed)
        assertEquals(0, streams.count)
    }

    @Test
    fun closeAllEndsThem() {
        val v = viewer()
        streams.closeAll()
        assertNull(runCatching { v.nextData() }.getOrNull())
    }
}

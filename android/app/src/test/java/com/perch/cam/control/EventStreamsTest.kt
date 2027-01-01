package com.perch.cam.control

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.OutputStream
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

    // Hold the header write so all 100 queue slots are available. Delay close independently.
    private class BlockedSocket : Socket() {
        val writing = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        private val closed = CountDownLatch(1)
        lateinit var writer: Thread
        var bytesWritten = 0

        override fun getOutputStream() = object : OutputStream() {
            override fun write(b: Int) {
                writer = Thread.currentThread()
                writing.countDown()
                closed.await(10, TimeUnit.SECONDS)
                bytesWritten++
            }
        }

        override fun close() {
            closing.countDown()
            allowClose.await(10, TimeUnit.SECONDS)
            super.close()
            closed.countDown()
        }
    }

    @Test(timeout = 20_000)
    fun aFullQueueKeepsItsSlotUntilTheNextEvent() {
        val socket = BlockedSocket()
        val slow = streams.prepare(socket, "slow")
        try {
            slow.open(byteArrayOf(1))
            assertTrue(socket.writing.await(5, TimeUnit.SECONDS))
            repeat(100) { streams.send(it.toString()) }
            assertEquals((0 until 100).map { it.toString() }, slow.waiting.toList())
            assertEquals(1, streams.count)
            assertEquals(1L, socket.closing.count)

            streams.send("100")
            assertEquals(0, streams.count)
            assertTrue(socket.closing.await(5, TimeUnit.SECONDS))
            // Revocation and shutdown still see the socket until close finishes.
            assertEquals(listOf(slow), streams.cancelUnauthorized { it != "slow" })
            assertEquals(listOf(slow), streams.cancelAll())
        } finally {
            socket.allowClose.countDown()
        }
        socket.writer.join(5_000)
        assertTrue("Writer did not exit", !socket.writer.isAlive)
        assertEquals(1, socket.bytesWritten)
    }

    @Test(timeout = 20_000)
    fun overflowAllowsReplacementWhileCloseBlocksAndKeepsTheOldestHealthyViewer() {
        val healthy = viewer()
        val socket = BlockedSocket()
        try {
            streams.prepare(socket, "slow").open(byteArrayOf(1))
            assertTrue(socket.writing.await(5, TimeUnit.SECONDS))
            repeat(100) {
                streams.send(it.toString())
                assertEquals(it.toString(), healthy.nextData())
            }
            val sender = thread(isDaemon = true) { streams.send("overflow") }
            assertTrue(socket.closing.await(5, TimeUnit.SECONDS))
            sender.join(5_000)
            assertTrue("Send waited for close", !sender.isAlive)
            assertEquals("overflow", healthy.nextData())
            assertEquals(1, streams.count)

            val replacement = viewer()
            streams.send("next")
            assertEquals("next", healthy.nextData())
            assertEquals("next", replacement.nextData())
            assertEquals(2, streams.count)
        } finally {
            socket.allowClose.countDown()
        }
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
    fun queuedAlertIsCheckedAgainBeforeWrite() {
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        val checking = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val sender = Thread.currentThread()
        val guarded = EventStreams {
            if (Thread.currentThread() !== sender) {
                checking.countDown()
                proceed.await(5, TimeUnit.SECONDS)
            }
            allowed.get()
        }
        try {
            Socket(server.inetAddress, server.localPort).use { peer ->
                peer.soTimeout = 5000
                guarded.prepare(server.accept(), "guest").open("hello\n".toByteArray())
                val reader = peer.getInputStream().bufferedReader()
                assertEquals("hello", reader.readLine())
                guarded.send("private")
                assertTrue(checking.await(5, TimeUnit.SECONDS))
                allowed.set(false)
                proceed.countDown()
                assertNull(reader.readLine())
            }
        } finally {
            proceed.countDown()
            guarded.closeAll()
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

package com.perch.cam.control

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.BufferedReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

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
        streams.open(server.accept(), "hello\n".toByteArray())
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
        streams.open(cancelled, byteArrayOf())
        streams.send("still connected")
        assertEquals("still connected", first.nextData())
        assertEquals("still connected", second.nextData())
        assertEquals(2, streams.count)
    }

    @Test
    fun closeAllEndsThem() {
        val v = viewer()
        streams.closeAll()
        assertNull(runCatching { v.nextData() }.getOrNull())
    }
}

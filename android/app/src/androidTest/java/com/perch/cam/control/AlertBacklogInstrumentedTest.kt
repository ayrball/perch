package com.perch.cam.control

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

@RunWith(AndroidJUnit4::class)
class AlertBacklogInstrumentedTest {
    @Test(timeout = 15000)
    fun overflowClosesBlockedWriterAndAllowsReconnect() {
        val streams = EventStreams(maxClients = 1)
        val address = InetAddress.getByName("127.0.0.1")
        val head = "ready\n".toByteArray()
        ServerSocket(0, 2, address).use { server ->
            try {
                Socket().use { stalled ->
                    stalled.receiveBufferSize = 4096
                    stalled.soTimeout = 4000
                    stalled.connect(InetSocketAddress(address, server.localPort), 2000)
                    val sender = server.accept().apply { sendBufferSize = 4096 }
                    streams.prepare(sender, "owner").open(head)
                    val reader = stalled.getInputStream().bufferedReader()
                    assertEquals("ready", reader.readLine())
                    // Stop reading until the camera fills the kernel buffer and its 100-event queue.
                    val event = "x".repeat(32768)
                    for (i in 1..512) {
                        streams.send(event)
                        if (streams.count == 0) break
                    }
                    assertEquals(0, streams.count)
                    try {
                        while (reader.readLine() != null) { /* Drain bytes sent before close. */ }
                    } catch (_: SocketException) {
                        // A reset also ends the stream. A read timeout must still fail the test.
                    }
                }
                Socket(address, server.localPort).use { replacement ->
                    replacement.soTimeout = 4000
                    streams.prepare(server.accept(), "owner").open(head)
                    val reader = replacement.getInputStream().bufferedReader()
                    assertEquals("ready", reader.readLine())
                    streams.send("42")
                    assertEquals("data: 42", reader.readLine())
                }
            } finally {
                streams.closeAll()
            }
        }
    }
}

package com.perch.cam.control

import android.util.Log
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Connections that stay open so an alert reaches a viewer at once, without the viewer asking again
 * and again. Each has its own thread, so they never take a worker from the other requests.
 */
class EventStreams(private val maxClients: Int = 8, private val heartbeatMs: Long = 50_000) {

    private inner class Client(val socket: Socket) {
        val waiting = LinkedBlockingQueue<String>(100)

        fun close() {
            runCatching { socket.close() }
            waiting.offer("{}") // wakes the thread up, which then sees the closed socket
        }

        fun run(head: ByteArray) {
            try {
                val out = socket.getOutputStream()
                out.write(head)
                out.flush()
                while (!socket.isClosed) {
                    val next = waiting.poll(heartbeatMs, TimeUnit.MILLISECONDS)
                    // The empty line in between shows both sides that the connection still works.
                    out.write((if (next == null) ":\n\n" else "data: $next\n\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            } catch (_: IOException) {
            } catch (_: InterruptedException) {
            } finally {
                clients.remove(this)
                runCatching { socket.close() }
            }
        }
    }

    private val clients = CopyOnWriteArrayList<Client>()
    val count: Int get() = clients.size

    /**
     * Takes over the socket. A phone that lost its Wi-Fi leaves a dead connection behind for many
     * minutes, so when all places are taken the oldest one goes, never the new one.
     */
    @Synchronized
    fun open(socket: Socket, head: ByteArray) {
        // Shutdown or a code change can cancel a pending stream before registration.
        if (socket.isClosed) return
        while (clients.size >= maxClients) clients.removeAt(0).close()
        val client = Client(socket)
        clients.add(client)
        thread(name = "perch-events", isDaemon = true) { client.run(head) }
    }

    fun send(json: String) = clients.forEach {
        if (!it.waiting.offer(json)) Log.w("Perch:EventStreams", "A viewer does not keep up")
    }

    fun closeAll() = clients.forEach { it.close() }
}

package com.perch.cam.control

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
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
class EventStreams(
    private val maxClients: Int = 8,
    private val heartbeatMs: Long = 50_000,
    private val isAuthorized: (String) -> Boolean = { true }
) {
    // A failed access check closes only this stream.
    private fun allowed(authorization: String, check: (String) -> Boolean = isAuthorized): Boolean =
        try { check(authorization) } catch (_: Exception) { false }

    internal inner class Client(val socket: Socket, val authorization: String) {
        @Volatile private var closing = false
        val waiting = LinkedBlockingQueue<String>(100)

        fun open(head: ByteArray) {
            val oldest = synchronized(registered) {
                // A cancelled handoff must not evict another viewer.
                if (closing || this !in registered) return
                if (socket.isClosed) {
                    registered.remove(this)
                    return
                }
                val evicted = if (clients.size >= maxClients) clients.removeAt(0) else null
                clients.add(this)
                evicted
            }
            // Closing a stale connection can block. Never hold either lock here.
            oldest?.close()
            if (!closing && !socket.isClosed) thread(name = "perch-events", isDaemon = true) { run(head) }
        }

        // Keep the socket visible to stop() until close completes, but release its slot now.
        fun cancel() = synchronized(registered) {
            closing = true
            clients.remove(this)
        }

        fun close() {
            cancel()
            runCatching { socket.close() }
            synchronized(registered) { registered.remove(this) }
            waiting.offer("{}") // wakes the thread up, which then sees the closed socket
        }

        private fun run(head: ByteArray) {
            try {
                val out = socket.getOutputStream()
                out.write(head)
                out.flush()
                while (!closing && !socket.isClosed) {
                    val next = waiting.poll(heartbeatMs, TimeUnit.MILLISECONDS)
                    if (closing) break
                    // The empty line in between shows both sides that the connection still works.
                    val frame = (if (next == null) ":\n\n" else "data: $next\n\n").toByteArray(Charsets.UTF_8)
                    // Access may have changed while the event waited behind a slow write.
                    if (!allowed(authorization) || closing) break
                    out.write(frame)
                    out.flush()
                }
            } catch (_: IOException) {
            } catch (_: InterruptedException) {
            } finally {
                close()
            }
        }
    }

    // Includes pending handoffs so revocation and shutdown cannot miss a stream.
    private val registered = mutableSetOf<Client>()
    private val clients = CopyOnWriteArrayList<Client>()
    val count: Int get() = clients.size

    /** Register under the server admission lock, then open outside it. */
    internal fun prepare(socket: Socket, authorization: String): Client =
        Client(socket, authorization).also { synchronized(registered) { registered.add(it) } }

    internal fun cancelUnauthorized(check: (String) -> Boolean = isAuthorized): List<Client> = synchronized(registered) {
        registered.filterNot { allowed(it.authorization, check) }.onEach { it.cancel() }
    }

    fun send(json: String) {
        // Check the active viewers outside the registry lock on this frequent send path.
        val checked = clients.associateWith { allowed(it.authorization) }
        val cancelled = synchronized(registered) {
            // Cancel before another sender can queue an event past a gap in the viewer's cursor.
            checked.filter { (client, authorized) ->
                client in clients && (!authorized || !client.waiting.offer(json))
            }.keys.onEach { it.cancel() }
        }
        // A blocked writer needs its socket closed, but close itself can also block.
        cancelled.forEach { client -> Dispatchers.IO.asExecutor().execute { client.close() } }
    }

    internal fun cancelAll(): List<Client> = synchronized(registered) {
        registered.toList().onEach { it.cancel() }
    }

    fun closeAll() = cancelAll().forEach { it.close() }
}

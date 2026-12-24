package com.perch.cam.away

import org.webrtc.DataChannel
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Carries one HTTP connection through a data channel: what arrives on one goes out on the other.
 *
 * Binary messages are the content. Text messages steer it: "a<bytes>" says how much was passed on,
 * so a slow reader never fills the memory, and "e" is the end of the content.
 */
internal class TunnelPipe(
    private val channel: DataChannel,
    /** The end of the socket is the end of the answer (camera), not a reader that gave up (viewer). */
    private val answers: Boolean,
    private val onClosed: (TunnelPipe) -> Unit
) : DataChannel.Observer {

    private val opened = CountDownLatch(1)
    private val incoming = LinkedBlockingQueue<ByteArray>()
    private val closed = AtomicBoolean()
    /** Sent and not confirmed yet. */
    private var underway = 0L
    private val window = Object()
    /** Guards the channel, which must not be touched after it was freed. Never taken in a callback. */
    private val channelLock = Any()
    private var freed = false
    @Volatile private var socket: Socket? = null

    init {
        channel.registerObserver(this)
        if (channel.state() == DataChannel.State.OPEN) opened.countDown()
    }

    /** Takes over [socket]. */
    fun start(socket: Socket) {
        this.socket = socket
        socket.soTimeout = 0
        socket.tcpNoDelay = true
        threads.execute { work { fromSocket(socket) } }
        threads.execute { work { toSocket(socket) } }
    }

    private fun work(step: () -> Unit) {
        try {
            step()
        } catch (_: IOException) {
            close()
        } catch (_: InterruptedException) {
            close()
        }
    }

    private fun fromSocket(socket: Socket) {
        if (!opened.await(OPEN_SECONDS, TimeUnit.SECONDS)) throw IOException("The channel did not open")
        val input = socket.getInputStream()
        val buffer = ByteArray(MESSAGE_BYTES)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            synchronized(window) {
                while (underway >= WINDOW_BYTES && !closed.get()) window.wait(1_000)
                underway += n
            }
            send(ByteBuffer.wrap(buffer.copyOf(n)), binary = true)
        }
        if (answers) send(text(END), binary = false) else close()
    }

    private fun toSocket(socket: Socket) {
        val output = socket.getOutputStream()
        var unconfirmed = 0
        while (true) {
            val next = incoming.take()
            if (next === STOP) break
            output.write(next)
            unconfirmed += next.size
            if (unconfirmed >= CONFIRM_BYTES) {
                send(text("a$unconfirmed"), binary = false)
                unconfirmed = 0
            }
        }
        output.flush()
        close()
    }

    private fun text(value: String) = ByteBuffer.wrap(value.toByteArray(Charsets.UTF_8))

    private fun send(data: ByteBuffer, binary: Boolean) = synchronized(channelLock) {
        if (freed || !channel.send(DataChannel.Buffer(data, binary))) throw IOException("The tunnel is closed")
    }

    // The callbacks run on WebRTC's own thread, so they never wait.

    override fun onMessage(buffer: DataChannel.Buffer) {
        val bytes = ByteArray(buffer.data.remaining()).also(buffer.data::get)
        if (buffer.binary) {
            if (incoming.size * MESSAGE_BYTES.toLong() > WINDOW_BYTES * 4) return close() // ignores our window
            if (bytes.isNotEmpty()) incoming.offer(bytes)
            return
        }
        val text = String(bytes, Charsets.UTF_8)
        if (text == END) incoming.offer(STOP)
        else if (text.startsWith("a")) text.drop(1).toLongOrNull()?.let { n ->
            synchronized(window) { underway -= n; window.notifyAll() }
        }
    }

    override fun onStateChange() {
        when (channel.state()) {
            DataChannel.State.OPEN -> opened.countDown()
            DataChannel.State.CLOSING, DataChannel.State.CLOSED -> if (answers) close() else incoming.offer(STOP)
            else -> Unit
        }
    }

    override fun onBufferedAmountChange(previousAmount: Long) = Unit

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        incoming.offer(STOP)
        opened.countDown()
        synchronized(window) { window.notifyAll() }
        threads.execute {
            runCatching { socket?.close() }
            synchronized(channelLock) {
                freed = true
                runCatching {
                    channel.unregisterObserver()
                    channel.close()
                    channel.dispose()
                }
            }
            onClosed(this)
        }
    }

    companion object {
        /** Every WebRTC version accepts messages of this size. */
        private const val MESSAGE_BYTES = 16 * 1024
        private const val WINDOW_BYTES = 1024L * 1024
        private const val CONFIRM_BYTES = 128 * 1024
        private const val OPEN_SECONDS = 15L
        private const val END = "e"
        private val STOP = ByteArray(0)

        val threads: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "perch-tunnel").apply { isDaemon = true } }
    }
}

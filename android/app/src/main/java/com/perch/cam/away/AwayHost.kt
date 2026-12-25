package com.perch.cam.away

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import com.perch.cam.streaming.IceGathering
import com.perch.cam.streaming.PeerFactory
import com.perch.cam.streaming.PeerObserverAdapter
import com.perch.cam.streaming.createAnswerSuspend
import com.perch.cam.streaming.peerConfig
import com.perch.cam.streaming.setLocalDescriptionSuspend
import com.perch.cam.streaming.setRemoteDescriptionSuspend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The camera's side of watching from anywhere. It stays in the camera's room at the service, and
 * answers viewers that know the access code with a tunnel to this phone's own control API.
 */
class AwayHost(context: Context, private val service: String, token: String, private val controlPort: Int) {

    private val tag = "Perch:AwayHost"
    private val appContext = context.applicationContext
    // Nothing that arrives from outside may stop the camera.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.w(tag, "Away", e) }
    )
    private val keys = AwayKeys(token)
    private val offers = OfferMemory<Reply>()
    private val tunnels = CopyOnWriteArrayList<Tunnel>()
    private val networkBack = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val _connected = MutableStateFlow(false)
    /** Viewers can find this camera now. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /** The newest servers that the service handed out; live video needs them too. */
    @Volatile
    var iceServers: List<PeerConnection.IceServer> = emptyList()
        private set

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { networkBack.tryEmit(Unit) }
    }

    fun start() {
        runCatching { appContext.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback) }
        scope.launch { stayConnected() }
    }

    fun stop() {
        runCatching { appContext.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
        scope.cancel()
        _connected.value = false
        tunnels.forEach { it.close() }
    }

    private suspend fun stayConnected() {
        var failures = 0
        while (true) {
            val socket = ServiceSocket(service, keys, "camera")
            var openedAt = 0L
            try {
                for (message in socket.messages) when (message["t"]) {
                    ServiceSocket.OPEN -> { openedAt = SystemClock.elapsedRealtime(); _connected.value = true }
                    "offer" -> {
                        val from = message["from"] as? String ?: continue
                        val offer = message["data"] as? String ?: continue
                        iceServers = ServiceSocket.iceServers(message)
                        scope.launch { answer(socket, from, offer) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(tag, "Left the service: ${e.message}")
            } finally {
                _connected.value = false
                socket.close()
            }
            // A connection that ends at once, for example because another phone uses the same code, is a failure too.
            failures = if (openedAt > 0 && SystemClock.elapsedRealtime() - openedAt > STEADY_MS) 1 else failures + 1
            // Not all cameras at the same moment, after the service was away.
            val wait = minOf(1_000L shl (failures - 1).coerceIn(0, 6), 60_000L)
            withTimeoutOrNull(wait / 2 + (Math.random() * wait).toLong()) { networkBack.first() }
        }
    }

    private suspend fun answer(socket: ServiceSocket, viewer: String, sealed: String) {
        val offer = keys.openOffer(sealed) ?: return // not one of our viewers
        // A viewer asks again when its first answer got lost. Somebody who recorded an offer can send it
        // again too. Both get the same answer, which costs nothing and is of no use without the viewer's keys.
        val reply = Reply(socket)
        if (!offers.isNew(sealed, reply)) {
            val earlier = offers.current(sealed) ?: return
            if (earlier.socket === socket || earlier.tunnel?.wasConnected == true) {
                earlier.answer?.let { socket.send("t" to "answer", "to" to viewer, "data" to it) }
                return
            }
            // This phone came back to the service, perhaps on another network, where the first answer leads nowhere.
            if (!offers.change(sealed, earlier, reply)) return
            earlier.tunnel?.close()
        }
        var made: Tunnel? = null
        try {
            // Somebody who is watching never has to make room for a new offer.
            if (tunnels.size >= MAX_TUNNELS) (tunnels.firstOrNull { !it.wasConnected } ?: return).close()
            val tunnel = Tunnel().also { made = it; reply.tunnel = it; tunnels.add(it) }
            val answer = keys.sealAnswer(tunnel.answer(offer), sealed)
            reply.answer = answer
            socket.send("t" to "answer", "to" to viewer, "data" to answer)
            delay(CONNECT_MS)
            if (!tunnel.wasConnected) tunnel.close()
        } catch (e: CancellationException) {
            made?.close()
            throw e
        } catch (e: Exception) {
            Log.w(tag, "Could not answer a viewer: ${e.message}")
            made?.close()
        } finally {
            offers.change(sealed, reply, null)
        }
    }

    /** What an offer got, for as long as its viewer may still need it. */
    private class Reply(val socket: ServiceSocket) {
        @Volatile var tunnel: Tunnel? = null
        @Volatile var answer: String? = null
    }

    private inner class Tunnel : PeerObserverAdapter() {
        @Volatile var wasConnected = false
        private val gathering = IceGathering(away = true)
        private val pipes = CopyOnWriteArrayList<TunnelPipe>()
        private val closed = AtomicBoolean()
        private var lost: Job? = null
        /** One change after the other, or an old "disconnected" could close a tunnel that works again. */
        private val inOrder = Dispatchers.Default.limitedParallelism(1)
        private val pc: PeerConnection = PeerFactory.get(appContext).createPeerConnection(peerConfig(iceServers), this)
            ?: throw IOException("Could not create peer connection")

        suspend fun answer(offer: String): String {
            pc.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.OFFER, offer))
            pc.setLocalDescriptionSuspend(pc.createAnswerSuspend())
            gathering.await()
            return pc.localDescription?.description ?: throw IOException("No local SDP")
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = gathering.onState(state)
        override fun onIceCandidate(candidate: IceCandidate) = gathering.onCandidate(candidate)

        override fun onDataChannel(channel: DataChannel) {
            // Only holds the tunnel open.
            if (channel.label() != TUNNEL_HTTP) return TunnelPipe.threads.execute { runCatching { channel.dispose() } }
            if (closed.get() || pipes.size >= MAX_PIPES) {
                return TunnelPipe.threads.execute { runCatching { channel.close(); channel.dispose() } }
            }
            val pipe = TunnelPipe(channel, answers = true) { pipes.remove(it) }
            pipes.add(pipe)
            TunnelPipe.threads.execute {
                try {
                    // Always this phone's own API, whatever the viewer asks for.
                    pipe.start(Socket().apply { connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), controlPort), 2_000) })
                } catch (_: IOException) {
                    pipe.close()
                }
            }
        }

        // Runs on WebRTC's own thread, where closing the connection would deadlock.
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            Log.d(tag, "Tunnel $state")
            scope.launch(inOrder) {
                when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> { wasConnected = true; lost?.cancel() }
                    PeerConnection.PeerConnectionState.DISCONNECTED -> { lost?.cancel(); lost = scope.launch { delay(LOST_MS); close() } }
                    PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> close()
                    else -> Unit
                }
            }
        }

        fun close() {
            tunnels.remove(this)
            if (!closed.compareAndSet(false, true)) return
            TunnelPipe.threads.execute {
                pipes.forEach { it.close() }
                runCatching { pc.dispose() }
            }
        }
    }

    private companion object {
        const val MAX_TUNNELS = 8
        const val MAX_PIPES = 32
        const val CONNECT_MS = 25_000L
        const val STEADY_MS = 30_000L
        const val LOST_MS = 15_000L
    }
}

/** The name of a data channel that carries one HTTP connection. */
internal const val TUNNEL_HTTP = "http"

/** The offers of the last hours, so that an old one can't start work on the phone again. */
internal class OfferMemory<T : Any>(private val size: Int = 500) {
    private val replies = object : LinkedHashMap<String, T?>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T?>) = size > this@OfferMemory.size
    }

    private fun id(sealed: String) = MessageDigest.getInstance("SHA-256").digest(sealed.toByteArray()).joinToString("") { "%02x".format(it) }

    /** True the first time only, and then [reply] is the current one. */
    @Synchronized
    fun isNew(sealed: String, reply: T): Boolean {
        val id = id(sealed)
        if (id in replies) return false
        replies[id] = reply
        return true
    }

    @Synchronized
    fun current(sealed: String): T? = replies[id(sealed)]

    /** False when [from] is not the current reply any more. The offer itself stays known. */
    @Synchronized
    fun change(sealed: String, from: T, to: T?): Boolean {
        val id = id(sealed)
        if (replies[id] !== from) return false
        replies[id] = to
        return true
    }
}

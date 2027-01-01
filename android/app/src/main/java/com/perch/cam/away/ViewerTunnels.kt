package com.perch.cam.away

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import com.perch.cam.viewer.AlertNetwork
import com.perch.cam.streaming.IceGathering
import com.perch.cam.streaming.PeerFactory
import com.perch.cam.streaming.PeerObserverAdapter
import com.perch.cam.streaming.createOfferSuspend
import com.perch.cam.streaming.peerConfig
import com.perch.cam.streaming.setLocalDescriptionSuspend
import com.perch.cam.streaming.setRemoteDescriptionSuspend
import com.perch.cam.viewer.PairedCamera
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** The way to a camera that is not on this network. */
interface AwayRoute {
    /** Connects when needed. The camera's API answers on this port of this phone. */
    suspend fun connect(camera: PairedCamera): Int
    /** The port while the connection works, or null. */
    fun port(camera: PairedCamera): Int?
    fun iceServers(camera: PairedCamera): List<PeerConnection.IceServer>
    /** The id of a camera that was away and can be reached again. */
    val cameraBack: Flow<String> get() = emptyFlow()
}

/** One tunnel per camera, shared by all screens, and closed when nobody used it for a minute. */
class ViewerTunnels private constructor(private val context: Context) : AwayRoute {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tunnels = ConcurrentHashMap<String, ViewerTunnel>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val absent = ConcurrentHashMap<String, AbsentCamera>()
    override val cameraBack = MutableSharedFlow<String>(extraBufferCapacity = 16)

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    internal val networks = AlertNetwork(runCatching { connectivity.activeNetwork }.getOrNull())

    init {
        runCatching {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    networks.available(network)
                    dropOldWaits()
                }
                override fun onLost(network: Network) {
                    networks.lost(network)
                    dropOldWaits()
                }
            })
        }
    }

    private fun dropOldWaits() {
        CloudSession.pace.forgetAll()
        absent.forEach { (key, wait) ->
            if (wait.generation != networks.generation && absent.remove(key, wait)) wait.socket.close()
        }
    }

    /** A new access code makes a new tunnel. */
    private fun key(camera: PairedCamera) = "${camera.id}|${camera.service}|${camera.token}"

    // Existing transfers can finish on the old tunnel. New requests rediscover the route.
    private fun usable(camera: PairedCamera) = tunnels[key(camera)]?.takeIf {
        it.generation == networks.generation && it.isUsable
    }

    override fun port(camera: PairedCamera): Int? = usable(camera)?.port

    override fun iceServers(camera: PairedCamera) = usable(camera)?.iceServers.orEmpty()

    override suspend fun connect(camera: PairedCamera): Int {
        val service = camera.service ?: throw IOException("This camera works only at home")
        val key = key(camera)
        return locks.getOrPut(key) { Mutex() }.withLock {
            usable(camera)?.let { return@withLock it.port }
            val generation = networks.generation
            absent[key]?.takeIf { it.generation == generation }?.let { it.askedAt = SystemClock.elapsedRealtime(); throw IOException("The camera is not connected to the service") }
            val keys = AwayKeys(camera.token)
            val tunnel = ViewerTunnel(context, scope, service, keys, generation) { gone -> tunnels.remove(key, gone) }
            try {
                tunnel.open()
                if (generation != networks.generation) throw IOException("Network changed during connection")
            } catch (e: CameraAwayException) {
                tunnel.close()
                if (generation != networks.generation) {
                    e.socket.close()
                    throw e
                }
                val wait = AbsentCamera(e.socket, generation)
                absent.put(key, wait)?.socket?.close()
                // A network callback may have swept the map just before insertion.
                if (generation != networks.generation) {
                    if (absent.remove(key, wait)) wait.socket.close()
                    throw e
                }
                scope.launch {
                    val back = try { wait.await() } finally { absent.remove(key, wait) }
                    if (back) CloudSession.pace.forget(keys.room)
                    if (back && generation == networks.generation) cameraBack.tryEmit(camera.id)
                }
                throw e
            } catch (e: Throwable) {
                tunnel.close()
                throw e
            }
            CloudSession.pace.forget(keys.room)
            tunnels[key] = tunnel
            tunnel.port
        }
    }

    companion object {
        @Volatile
        private var instance: ViewerTunnels? = null

        fun get(context: Context): ViewerTunnels = instance ?: synchronized(this) {
            instance ?: ViewerTunnels(context.applicationContext).also { instance = it }
        }
    }
}

/** The service knows no such camera at the moment. [socket] is still open and hears when it comes back. */
private class CameraAwayException(val socket: ServiceSocket) : IOException("The camera is not connected to the service")

/** Waits on one connection, which costs nothing, in place of asking the service every few seconds. */
private class AbsentCamera(val socket: ServiceSocket, val generation: Long) {
    @Volatile var askedAt = SystemClock.elapsedRealtime()

    /** True when the camera is back. False when the connection ended or no screen asks for the camera any more. */
    suspend fun await(): Boolean = coroutineScope {
        val unused = launch {
            while (SystemClock.elapsedRealtime() - askedAt < UNUSED_MS) delay(5_000)
            socket.close()
        }
        try {
            for (message in socket.messages) if (message["t"] == "ready") return@coroutineScope true
            false
        } catch (_: IOException) {
            false // asked again on a new connection
        } finally {
            unused.cancel()
            socket.close()
        }
    }

    private companion object {
        const val UNUSED_MS = 30_000L
    }
}

/**
 * The viewer's side of a tunnel. Every connection to [port] of this phone comes out at the camera's
 * control API. Other apps can reach the port too, but they lack the access code that the API needs.
 */
private class ViewerTunnel(
    context: Context,
    private val scope: CoroutineScope,
    private val service: String,
    private val keys: AwayKeys,
    val generation: Long,
    private val onClosed: (ViewerTunnel) -> Unit
) : PeerObserverAdapter() {

    private val tag = "Perch:Tunnel"
    private val factory = PeerFactory.get(context)
    private val gathering = IceGathering(away = true)
    private val connected = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean()
    private val pipes = CopyOnWriteArrayList<TunnelPipe>()
    private var pc: PeerConnection? = null
    private var holder: DataChannel? = null
    private var server: ServerSocket? = null
    private var lost: Job? = null
    /** One change after the other, or an old "disconnected" could close a tunnel that works again. */
    private val inOrder = Dispatchers.Default.limitedParallelism(1)
    private val openedAt = SystemClock.elapsedRealtime()
    @Volatile private var usedAt = openedAt

    var iceServers: List<PeerConnection.IceServer> = emptyList()
        private set
    val port: Int get() = server?.localPort ?: throw IOException("The tunnel is closed")
    val isUsable: Boolean get() = !closed.get() && server != null && SystemClock.elapsedRealtime() - openedAt < MAX_AGE_MS

    suspend fun open() {
        val socket = ServiceSocket(service, keys, "viewer")
        var waits = false
        try {
            withTimeoutOrNull(OPEN_MS) { introduce(socket) } ?: throw IOException("The camera did not answer")
        } catch (e: CameraAwayException) {
            waits = true
            throw e
        } finally {
            if (!waits) socket.close() // the two phones need no introduction any more
        }
        withTimeoutOrNull(CONNECT_MS) { connected.await() } ?: throw IOException("No way to the camera was found")
        val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = listener
        if (closed.get()) { listener.close(); throw IOException("The tunnel closed") }
        TunnelPipe.threads.execute { accept(listener) }
        scope.launch { closeWhenIdle() }
        Log.d(tag, "Connected in ${SystemClock.elapsedRealtime() - openedAt} ms")
    }

    private suspend fun introduce(socket: ServiceSocket) {
        var offer: String? = null
        for (message in socket.messages) when (message["t"]) {
            "away" -> throw CameraAwayException(socket)
            "ready" -> {
                if (offer == null) {
                    iceServers = ServiceSocket.iceServers(message)
                    offer = keys.sealOffer(createOffer())
                }
                // A second "ready" is a camera that came back, for example on another network.
                socket.send("t" to "offer", "data" to offer)
            }
            "answer" -> {
                val sent = offer ?: continue
                val answer = keys.openAnswer(message["data"] as? String ?: "", sent) ?: continue
                pc!!.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.ANSWER, answer))
                return
            }
        }
    }

    private suspend fun createOffer(): String {
        val pc = factory.createPeerConnection(peerConfig(iceServers), this) ?: throw IOException("Could not create peer connection")
        this.pc = pc
        holder = pc.createDataChannel("hold", DataChannel.Init()) // an offer needs something to offer
        pc.setLocalDescriptionSuspend(pc.createOfferSuspend())
        gathering.await()
        return pc.localDescription?.description ?: throw IOException("No local SDP")
    }

    private fun accept(listener: ServerSocket) {
        while (true) {
            val socket = try { listener.accept() } catch (_: IOException) { return }
            usedAt = SystemClock.elapsedRealtime()
            val channel = try {
                synchronized(this) { if (closed.get()) null else pc?.createDataChannel(TUNNEL_HTTP, DataChannel.Init()) }
            } catch (_: RuntimeException) { null }
            if (channel == null) { runCatching { socket.close() }; continue }
            val pipe = TunnelPipe(channel, answers = false) { pipes.remove(it); usedAt = SystemClock.elapsedRealtime() }
            pipes.add(pipe)
            pipe.start(socket)
            if (closed.get()) pipe.close()
        }
    }

    private suspend fun closeWhenIdle() {
        while (!closed.get()) {
            delay(10_000)
            if (pipes.isEmpty() && SystemClock.elapsedRealtime() - usedAt > IDLE_MS) close()
        }
    }

    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = gathering.onState(state)
    override fun onIceCandidate(candidate: IceCandidate) = gathering.onCandidate(candidate)

    // Runs on WebRTC's own thread, where closing the connection would deadlock.
    override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
        Log.d(tag, "Tunnel $state")
        scope.launch(inOrder) {
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> { connected.complete(Unit); lost?.cancel() }
                PeerConnection.PeerConnectionState.DISCONNECTED -> { lost?.cancel(); lost = scope.launch { delay(LOST_MS); close() } }
                PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> close()
                else -> Unit
            }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        connected.completeExceptionally(IOException("No way to the camera was found"))
        onClosed(this)
        TunnelPipe.threads.execute {
            runCatching { server?.close() }
            pipes.forEach { it.close() }
            synchronized(this) {
                runCatching { holder?.dispose() }
                runCatching { pc?.dispose() }
                pc = null
            }
        }
    }

    private companion object {
        const val OPEN_MS = 20_000L
        const val CONNECT_MS = 20_000L
        const val LOST_MS = 5_000L
        const val IDLE_MS = 60_000L
        /** The relay access that came with the tunnel ends some hours later. */
        const val MAX_AGE_MS = 6 * 3600_000L
    }
}

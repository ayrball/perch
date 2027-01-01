package com.perch.cam.away

import com.perch.cam.PerchApp
import com.perch.cam.util.MiniJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.webrtc.PeerConnection
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One connection to a room at the Perch service. [messages] ends when the connection does. */
internal class ServiceSocket(service: String, keys: AwayKeys, role: String) {

    private val incoming = Channel<Map<String, Any?>>(32)
    val messages: ReceiveChannel<Map<String, Any?>> = incoming

    @Volatile private var socket: WebSocket? = null
    private var closed = false
    private var connection: Job? = null

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { incoming.trySend(mapOf("t" to OPEN)) }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = MiniJson.parseObject(text) ?: return
            if (incoming.trySend(message).isFailure) close()
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            incoming.close(IOException("The service closed the connection ($code)"))
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            // Transport exceptions can include handshake headers. Only report the status.
            incoming.close(IOException("The service can't be reached (${response?.code ?: "offline"})"))
        }
    }

    init {
        if (AccountConfig.configured?.matches(service) != true) {
            open(service, keys, role, null)
        } else {
            connection = CoroutineScope(Dispatchers.IO).launch {
                try {
                    val account = checkNotNull(CloudSession.get(PerchApp.instance))
                    // The camera may start before settings open. Wait without polling or using tickets.
                    val session = if (role == "camera") account.login.first { it != null } else account.login.value
                    checkNotNull(session)
                    val ticket = account.ticket(session, service, keys.room, role, keys.shared)
                    check(account.login.value === session)
                    open(service, keys, role, ticket)
                    account.login.first { it !== session }
                    close()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    incoming.close(IOException("Perch account connection unavailable"))
                }
            }
        }
    }

    @Synchronized
    private fun open(service: String, keys: AwayKeys, role: String, ticket: String?) {
        if (closed) return
        val transport = if (ticket == null) client else publicClient
        socket = transport.newWebSocket(roomRequest(service, keys.room, role, keys.auth, ticket), listener)
    }

    fun send(vararg message: Pair<String, String>): Boolean = socket?.send(MiniJson.stringify(mapOf(*message))) == true

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        connection?.cancel()
        socket?.let { if (!it.close(1000, null)) it.cancel() }
        socket = null
        incoming.close(IOException("Closed"))
    }

    companion object {
        /** The type of the first message: the service accepted the connection. */
        const val OPEN = "open"

        /** WebRTC refuses the whole list for one address that it can't read. */
        private val ICE_URL = Regex("""(stun|turns?):[A-Za-z0-9.-]{1,253}(:\d{1,5})?(\?transport=(udp|tcp))?""")

        private val client by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                // Shows a dead connection, and costs the service nothing.
                .pingInterval(45, TimeUnit.SECONDS)
                .followRedirects(false)
                .retryOnConnectionFailure(true)
                .build()
        }

        private val publicClient by lazy { client.newBuilder().retryOnConnectionFailure(false).build() }

        /** The STUN and TURN servers in a message. */
        fun iceServers(message: Map<String, Any?>): List<PeerConnection.IceServer> =
            (message["ice"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().mapNotNull { server ->
                val urls = (server["urls"] as? List<*>).orEmpty().filterIsInstance<String>().filter(ICE_URL::matches)
                    // Or for a relay without a name and a password.
                    .filter { it.startsWith("stun:") || (server["username"] as? String).orEmpty().isNotEmpty() && (server["credential"] as? String).orEmpty().isNotEmpty() }
                if (urls.isEmpty()) null else PeerConnection.IceServer.builder(urls)
                    .setUsername(server["username"] as? String ?: "")
                    .setPassword(server["credential"] as? String ?: "")
                    .createIceServer()
            }
    }
}

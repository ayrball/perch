package com.perch.cam.away

import com.perch.cam.util.MiniJson
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import okhttp3.OkHttpClient
import okhttp3.Request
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

    private val socket = client.newWebSocket(
        Request.Builder()
            .url("$service/v1/rooms/${keys.room}/$role")
            // Not in the address, where a log could keep it.
            .header("Sec-WebSocket-Protocol", "perch1, key.${keys.auth}")
            .build(),
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { incoming.trySend(mapOf("t" to OPEN)) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = MiniJson.parseObject(text) ?: return
                // The service sends a handful of messages; more than fit here is not normal.
                if (incoming.trySend(message).isFailure) close()
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                incoming.close(IOException("The service closed the connection ($code)"))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                incoming.close(IOException("The service can't be reached: ${response?.code ?: t.message}"))
            }
        }
    )

    fun send(vararg message: Pair<String, String>): Boolean = socket.send(MiniJson.stringify(mapOf(*message)))

    fun close() {
        if (!socket.close(1000, null)) socket.cancel()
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

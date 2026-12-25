package com.perch.cam.viewer

import android.content.Context
import android.util.Log
import com.perch.cam.streaming.IceGathering
import com.perch.cam.streaming.PeerFactory
import com.perch.cam.streaming.PeerObserverAdapter
import com.perch.cam.streaming.createOfferSuspend
import com.perch.cam.streaming.peerConfig
import com.perch.cam.streaming.setLocalDescriptionSuspend
import com.perch.cam.streaming.setRemoteDescriptionSuspend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.MediaStreamTrack
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.io.IOException

/** Receives one camera's live video and draws it on a [VideoSink]. */
class LiveConnection(private val context: Context, private val client: CameraClient) {

    private val tag = "Perch:Live"

    /** Plays until cancelled, and connects again whenever the video stops. */
    suspend fun play(sink: VideoSink, onProblem: (String?) -> Unit) {
        var failures = 0
        while (true) {
            try {
                session(sink) { failures = 0; onProblem(null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                Log.d(tag, "Live video ended: ${e.message}")
                onProblem(if (e is CameraHttpException && e.status == 503) "4 people are watching already" else "Connecting")
            }
            delay(minOf(1_000L shl (failures - 1).coerceIn(0, 4), 10_000L))
        }
    }

    private suspend fun session(sink: VideoSink, onConnected: () -> Unit) {
        // Decided once: the offer has to match the way it is sent.
        val away = client.awayServers()
        val gathering = IceGathering(away != null)
        val connected = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<String>()
        val pc = PeerFactory.get(context).createPeerConnection(
            peerConfig(away.orEmpty()),
            object : PeerObserverAdapter() {
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = gathering.onState(state)
                override fun onIceCandidate(candidate: IceCandidate) = gathering.onCandidate(candidate)

                override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                    when (state) {
                        PeerConnection.PeerConnectionState.CONNECTED -> connected.complete(Unit)
                        PeerConnection.PeerConnectionState.DISCONNECTED,
                        PeerConnection.PeerConnectionState.FAILED,
                        PeerConnection.PeerConnectionState.CLOSED -> ended.complete("connection $state")
                        else -> Unit
                    }
                }
            }
        ) ?: throw IOException("Could not create peer connection")

        var track: VideoTrack? = null
        var sessionPath: String? = null
        try {
            val transceiver = pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            )
            track = (transceiver.receiver.track() as? VideoTrack)?.also { it.addSink(sink) }
            pc.setLocalDescriptionSuspend(pc.createOfferSuspend())
            gathering.await()
            val offer = pc.localDescription?.description ?: throw IOException("No local SDP")
            val (answer, path) = client.openLive(offer, away != null)
            sessionPath = path
            pc.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.ANSWER, answer))
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connected.await() } ?: throw IOException("Timed out")
            onConnected()
            throw IOException(ended.await())
        } finally {
            withContext(NonCancellable) {
                runCatching { track?.removeSink(sink) }
                runCatching { pc.dispose() }
                sessionPath?.let { p -> runCatching { withTimeout(2_000) { client.closeLive(p) } } }
            }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 12_000L
    }
}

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
import com.perch.cam.streaming.speechConstraints
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.IceCandidate
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import java.io.IOException

/**
 * Live sound with one camera, both ways. It exists while somebody listens or talks; this phone's
 * microphone is only open while [setTalking] is on.
 */
class TalkConnection(private val context: Context, private val client: CameraClient) {

    private val lock = Any()
    private var sender: RtpSender? = null
    private var microphone: AudioTrack? = null
    private var source: AudioSource? = null
    private var incoming: AudioTrack? = null
    private var talking = false
    private var listening = true

    /** Needs the microphone permission. */
    fun setTalking(on: Boolean) = synchronized(lock) {
        talking = on
        applyTalking()
    }

    fun setListening(on: Boolean): Unit = synchronized(lock) {
        listening = on
        incoming?.setEnabled(on)
    }

    private fun applyTalking() {
        val sender = sender ?: return
        if (talking == (microphone != null)) return
        if (talking) {
            val factory = PeerFactory.get(context)
            val created = factory.createAudioSource(speechConstraints())
            source = created
            microphone = factory.createAudioTrack("viewer-mic", created).also { sender.setTrack(it, false) }
        } else {
            sender.setTrack(null, false)
            closeMicrophone()
        }
    }

    private fun closeMicrophone() {
        microphone?.dispose()
        microphone = null
        source?.dispose()
        source = null
    }

    /** Stays connected until cancelled. Throws when it cannot connect, or the connection ends. */
    suspend fun run(onConnected: (hears: Boolean) -> Unit): Nothing {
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
                        PeerConnection.PeerConnectionState.FAILED,
                        PeerConnection.PeerConnectionState.CLOSED -> ended.complete("connection $state")
                        else -> Unit
                    }
                }
            }
        ) ?: throw IOException("Could not create peer connection")
        var session: CameraClient.LiveSession? = null
        try {
            val transceiver = pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
            )
            pc.setLocalDescriptionSuspend(pc.createOfferSuspend())
            gathering.await()
            val (answer, opened) = client.openLive(pc.localDescription?.description ?: throw IOException("No local SDP"), away != null)
            session = opened
            pc.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.ANSWER, answer))
            synchronized(lock) {
                sender = transceiver.sender
                incoming = (transceiver.receiver.track() as? AudioTrack)?.also { it.setEnabled(listening) }
                applyTalking()
            }
            withTimeoutOrNull(12_000) { connected.await() } ?: throw IOException("Timed out")
            onConnected("a=sendrecv" in answer || "a=sendonly" in answer)
            throw IOException(ended.await())
        } finally {
            withContext(NonCancellable) {
                synchronized(lock) {
                    runCatching { sender?.setTrack(null, false) }
                    sender = null
                    incoming = null
                    closeMicrophone()
                }
                runCatching { pc.dispose() }
                session?.let { runCatching { withTimeout(2_000) { client.closeLive(it) } } }
                Log.d("Perch:Talk", "Live sound ended")
            }
        }
    }
}

package com.perch.cam.streaming

import android.content.Context
import android.media.AudioAttributes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Process-wide WebRTC factory; creating it is expensive and it is safe to keep forever. */
internal object PeerFactory {
    @Volatile
    private var factory: PeerConnectionFactory? = null

    /** Shared by the encoder, the decoder and every on-screen renderer, so frames stay on the GPU. */
    val egl: EglBase by lazy { EglBase.create() }

    fun get(context: Context): PeerConnectionFactory = factory ?: synchronized(this) {
        factory ?: build(context).also { factory = it }
    }

    private fun build(context: Context): PeerConnectionFactory {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions()
        )
        // The microphone only opens while a connection sends sound, and it closes again after.
        // Echo is removed in software: old phones do that badly when the sound comes from the
        // loudspeaker and not from the earpiece.
        val audio = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA) // the loudspeaker, at media volume
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .createAudioDeviceModule()
        return PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
    }
}

internal fun peerConfig(iceServers: List<PeerConnection.IceServer>) = PeerConnection.RTCConfiguration(iceServers).apply {
    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
}

/** Waits until this phone knows its own addresses, as they all go out in one message. */
internal class IceGathering(private val away: Boolean) {
    private val complete = CompletableDeferred<Unit>()
    private val relayed = CompletableDeferred<Unit>()

    fun onState(state: PeerConnection.IceGatheringState) {
        if (state == PeerConnection.IceGatheringState.COMPLETE) complete.complete(Unit)
    }

    fun onCandidate(candidate: IceCandidate) {
        if (" typ relay" in candidate.sdp) relayed.complete(Unit)
    }

    suspend fun await() {
        if (!away) {
            withTimeoutOrNull(HOME_MS) { complete.await() }
            return
        }
        // A blocked server is only given up after many seconds. The relay is the last address to
        // come, and the one that always works, so there is no reason to wait much longer.
        withTimeoutOrNull(AWAY_MS) {
            select { complete.onAwait {}; relayed.onAwait { delay(AFTER_RELAY_MS) } }
        }
    }

    private companion object {
        const val HOME_MS = 2_000L
        const val AWAY_MS = 6_000L
        const val AFTER_RELAY_MS = 200L
    }
}

/** How much speech is cleaned up before it is sent. */
internal fun speechConstraints() = MediaConstraints().apply {
    for (name in listOf("googEchoCancellation", "googNoiseSuppression", "googAutoGainControl", "googHighpassFilter")) {
        mandatory.add(MediaConstraints.KeyValuePair(name, "true"))
    }
}

/** PeerConnection.Observer with every callback defaulted, so sessions override only what they use. */
internal open class PeerObserverAdapter : PeerConnection.Observer {
    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
    override fun onIceCandidate(candidate: IceCandidate) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
    override fun onAddStream(stream: MediaStream) = Unit
    override fun onRemoveStream(stream: MediaStream) = Unit
    override fun onDataChannel(channel: DataChannel) = Unit
    override fun onRenegotiationNeeded() = Unit
}

internal suspend fun PeerConnection.createOfferSuspend(): SessionDescription =
    suspendCancellableCoroutine { cont ->
        createOffer(object : SdpResultObserver() {
            override fun onCreateSuccess(sdp: SessionDescription) = cont.resume(sdp)
            override fun onCreateFailure(error: String?) =
                cont.resumeWithException(IOException("createOffer failed: $error"))
        }, MediaConstraints())
    }

internal suspend fun PeerConnection.setLocalDescriptionSuspend(sdp: SessionDescription) =
    suspendCancellableCoroutine { cont ->
        setLocalDescription(object : SdpResultObserver() {
            override fun onSetSuccess() = cont.resume(Unit)
            override fun onSetFailure(error: String?) =
                cont.resumeWithException(IOException("setLocalDescription failed: $error"))
        }, sdp)
    }

internal suspend fun PeerConnection.setRemoteDescriptionSuspend(sdp: SessionDescription) =
    suspendCancellableCoroutine { cont ->
        setRemoteDescription(object : SdpResultObserver() {
            override fun onSetSuccess() = cont.resume(Unit)
            override fun onSetFailure(error: String?) =
                cont.resumeWithException(IOException("setRemoteDescription failed: $error"))
        }, sdp)
    }

internal open class SdpResultObserver : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) = Unit
    override fun onSetSuccess() = Unit
    override fun onCreateFailure(error: String?) = Unit
    override fun onSetFailure(error: String?) = Unit
}

internal suspend fun PeerConnection.createAnswerSuspend(): SessionDescription =
    suspendCancellableCoroutine { cont ->
        createAnswer(object : SdpResultObserver() {
            override fun onCreateSuccess(sdp: SessionDescription) = cont.resume(sdp)
            override fun onCreateFailure(error: String?) =
                cont.resumeWithException(IOException("createAnswer failed: $error"))
        }, MediaConstraints())
    }

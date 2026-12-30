package com.perch.cam.streaming

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.perch.cam.camera.Brightening
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.io.IOException
import java.util.UUID

/** What a viewer gets back: the SDP answer, and the id it uses to end the session. */
data class WhepAnswer(val sessionId: String, val sdp: String)

/** Every viewer slot is taken. */
class TooManyViewersException : IOException("Too many people are watching")

/** The offer was not something this phone can answer. */
class BadOfferException(message: String) : IOException(message)

/** Updated under the viewer mutex. Overlapping listeners share one session. */
internal class CallSessions {
    private var nextId = 0L
    private val active = MutableStateFlow<Long?>(null)
    val id = active.asStateFlow()

    fun update(count: Int) {
        if (count == 0) active.value = null
        else if (active.value == null) active.value = ++nextId
    }
}

/**
 * Serves live video straight from the phone: each viewer sends a WebRTC offer (WHEP) and gets the
 * camera over its own peer connection, so no media server is needed. All viewers share one video
 * source, and frames are only converted while somebody is watching.
 *
 * Sound uses a connection of its own: an offer with only audio. It exists while a viewer listens or
 * talks, so the microphone is never open for somebody who only watches.
 */
class WhepServer(
    context: Context,
    private val maxViewers: Int = MAX_VIEWERS,
    /** Whether viewers may hear this phone's microphone now. */
    private val micAllowed: () -> Boolean = { false }
) : FrameSink {

    private val tag = "Perch:WhepServer"
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val converter = I420Converter()
    private val limiter = FrameRateLimiter(StreamConfig.DEFAULT_FPS)

    private class Viewer(val pc: PeerConnection, val isCall: Boolean, val familyToken: String?) {
        @Volatile var connected = false
        /** While the offer is being answered nothing else may dispose the connection. */
        var negotiating = true
        var closeRequested = false
        var graceJob: Job? = null
    }

    // Guarded by [mutex].
    private val viewers = LinkedHashMap<String, Viewer>()
    private var track: VideoTrack? = null
    private var microphone: AudioTrack? = null
    private var microphoneSource: AudioSource? = null
    private var released = false

    // Guarded by [frameLock]: the camera thread must never feed a source that is being disposed.
    private val frameLock = Any()
    private var source: VideoSource? = null

    private val _viewerCount = MutableStateFlow(0)
    val viewerCount: StateFlow<Int> = _viewerCount.asStateFlow()

    private val _callCount = MutableStateFlow(0)
    /** Viewers who listen or talk now. */
    val callCount: StateFlow<Int> = _callCount.asStateFlow()

    private val sessions = CallSessions()
    internal val callSession = sessions.id

    private fun count() {
        _viewerCount.value = viewers.values.count { !it.isCall }
        val calls = viewers.values.count { it.isCall }
        sessions.update(calls)
        _callCount.value = calls
    }

    fun setFrameRateLimit(fps: Int) = limiter.setFps(fps)

    override fun onFrame(image: ImageProxy, brighten: Brightening?) {
        if (_viewerCount.value == 0) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (!limiter.accept(now)) return
        val buffer = try {
            converter.convert(image, brighten)
        } catch (e: Exception) {
            Log.w(tag, "Dropping frame: conversion failed (${e.javaClass.simpleName})")
            return
        }
        push(VideoFrame(buffer, 0, now))
    }

    /** Sends one frame to every viewer and releases it. */
    internal fun push(frame: VideoFrame) {
        try {
            synchronized(frameLock) { source?.capturerObserver?.onFrameCaptured(frame) }
        } finally {
            frame.release()
        }
    }

    /**
     * Answers a viewer's offer. The session ends by [close], or by itself when the viewer is gone.
     * [awayServers] help to reach a viewer on another network; null for one on this network.
     */
    suspend fun open(
        offerSdp: String,
        awayServers: List<PeerConnection.IceServer>? = null,
        familyToken: String? = null,
    ): WhepAnswer {
        val id = UUID.randomUUID().toString()
        val gathering = IceGathering(away = awayServers != null)
        val isCall = "m=audio" in offerSdp && "m=video" !in offerSdp

        val viewer = mutex.withLock {
            if (released) throw IOException("The camera is stopping")
            if (viewers.values.count { it.isCall == isCall } >= (if (isCall) MAX_CALLS else maxViewers)) throw TooManyViewersException()
            val factory = PeerFactory.get(appContext)
            val pc = factory.createPeerConnection(peerConfig(awayServers.orEmpty()), observerFor(id, gathering))
                ?: throw IOException("Could not create peer connection")
            Viewer(pc, isCall, familyToken).also {
                viewers[id] = it
                count()
            }
        }

        try {
            try {
                viewer.pc.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.OFFER, offerSdp))
            } catch (e: IOException) {
                throw BadOfferException("Invalid offer")
            }
            // Added after the offer, the track attaches to the viewer's receive-only video section.
            mutex.withLock {
                if (released || viewers[id] !== viewer) throw IOException("The camera is stopping")
                if (!isCall) viewer.pc.addTrack(sharedTrack(), listOf("perch"))
                else if (micAllowed()) viewer.pc.addTrack(sharedMicrophone(), listOf("perch"))
            }
            viewer.pc.setLocalDescriptionSuspend(viewer.pc.createAnswerSuspend())
            // Non-trickle: the answer carries every address this phone can be reached on.
            gathering.await()
            limitBitrate(viewer.pc)
            val sdp = viewer.pc.localDescription?.description ?: throw IOException("No local SDP")
            if (!finishNegotiation(viewer)) throw IOException("The camera is stopping")

            // A viewer that never connects (closed tab, blocked network) must free its slot.
            scope.launch {
                delay(CONNECT_TIMEOUT_MS)
                if (!viewer.connected) close(id)
            }
            return WhepAnswer(id, sdp)
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                finishNegotiation(viewer)
                close(id)
            }
            throw e
        }
    }

    /** Returns false when the session was closed meanwhile; the connection is disposed then. */
    private suspend fun finishNegotiation(viewer: Viewer): Boolean = mutex.withLock {
        if (!viewer.negotiating) return@withLock !viewer.closeRequested
        viewer.negotiating = false
        if (viewer.closeRequested) runCatching { viewer.pc.dispose() }
        !viewer.closeRequested
    }

    /** Ends a session. Returns false when there is no such session. */
    suspend fun close(id: String): Boolean = mutex.withLock {
        val viewer = viewers.remove(id) ?: return@withLock false
        count()
        viewer.graceJob?.cancel()
        if (viewer.negotiating) viewer.closeRequested = true else runCatching { viewer.pc.dispose() }
        if (viewers.values.none { it.isCall }) closeMicrophone()
        Log.d(tag, "Viewer left, ${viewers.size} connected")
        true
    }

    /** Ends every session, e.g. when the access token changes. */
    suspend fun closeAll() {
        mutex.withLock { viewers.keys.toList() }.forEach { close(it) }
    }

    /** Owner sessions have no family token and stay connected. */
    suspend fun closeRevokedFamily(validTokens: Set<String>) {
        mutex.withLock {
            viewers.filterValues { it.familyToken != null && it.familyToken !in validTokens }.keys.toList()
        }.forEach { close(it) }
    }

    /** Ends live sound only. */
    suspend fun closeCalls() {
        mutex.withLock { viewers.filterValues { it.isCall }.keys.toList() }.forEach { close(it) }
    }

    /** Late frames own their buffers. frameLock protects the source and the converter locks its scratch buffer. */
    suspend fun release() {
        mutex.withLock { released = true }
        closeAll()
        scope.cancel()
        mutex.withLock {
            runCatching { track?.dispose() }
            track = null
            closeMicrophone()
            synchronized(frameLock) {
                runCatching { source?.dispose() }
                source = null
            }
        }
        converter.release()
    }

    private fun sharedMicrophone(): AudioTrack = microphone ?: run {
        val factory = PeerFactory.get(appContext)
        val created = factory.createAudioSource(speechConstraints())
        microphoneSource = created
        factory.createAudioTrack("perch-mic", created).also { microphone = it }
    }

    private fun closeMicrophone() {
        runCatching { microphone?.dispose() }
        microphone = null
        runCatching { microphoneSource?.dispose() }
        microphoneSource = null
    }

    private fun sharedTrack(): VideoTrack = track ?: run {
        val factory = PeerFactory.get(appContext)
        val created = factory.createVideoSource(false)
        created.capturerObserver.onCapturerStarted(true)
        synchronized(frameLock) { source = created }
        factory.createVideoTrack("perch-live", created).also { track = it }
    }

    private fun limitBitrate(pc: PeerConnection) {
        val sender = pc.senders.firstOrNull { it.track()?.kind() == "video" } ?: return
        val params = sender.parameters
        if (params.encodings.isEmpty()) return
        params.encodings.forEach { it.maxBitrateBps = MAX_BITRATE_BPS }
        sender.setParameters(params)
    }

    private fun observerFor(id: String, gathering: IceGathering) = object : PeerObserverAdapter() {
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = gathering.onState(state)
        override fun onIceCandidate(candidate: IceCandidate) = gathering.onCandidate(candidate)

        // Runs on WebRTC's signalling thread, where disposing the connection would deadlock.
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            scope.launch { onStateChanged(id, state) }
        }
    }

    private suspend fun onStateChanged(id: String, state: PeerConnection.PeerConnectionState) {
        when (state) {
            PeerConnection.PeerConnectionState.CONNECTED -> mutex.withLock {
                viewers[id]?.let { it.connected = true; it.graceJob?.cancel() }
            }
            // Often a short Wi-Fi drop: only give up when it does not come back.
            PeerConnection.PeerConnectionState.DISCONNECTED -> mutex.withLock {
                viewers[id]?.let {
                    it.graceJob?.cancel()
                    it.graceJob = scope.launch { delay(DISCONNECT_GRACE_MS); close(id) }
                }
            }
            PeerConnection.PeerConnectionState.FAILED,
            PeerConnection.PeerConnectionState.CLOSED -> close(id)
            else -> Unit
        }
    }

    companion object {
        /** Each viewer costs one video encode, which is what an old phone runs out of first. */
        const val MAX_VIEWERS = 4
        const val MAX_CALLS = 2
        private const val MAX_BITRATE_BPS = 2_000_000
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val DISCONNECT_GRACE_MS = 8_000L
    }
}

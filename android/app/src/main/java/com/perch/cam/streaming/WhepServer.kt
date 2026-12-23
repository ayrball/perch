package com.perch.cam.streaming

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull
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

/**
 * Serves live video straight from the phone: each viewer sends a WebRTC offer (WHEP) and gets the
 * camera over its own peer connection, so no media server is needed. All viewers share one video
 * source, and frames are only converted while somebody is watching.
 */
class WhepServer(context: Context, private val maxViewers: Int = MAX_VIEWERS) : FrameSink {

    private val tag = "Perch:WhepServer"
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val converter = I420Converter()
    private val limiter = FrameRateLimiter(StreamConfig.DEFAULT_FPS)

    private class Viewer(val pc: PeerConnection) {
        @Volatile var connected = false
        /** While the offer is being answered nothing else may dispose the connection. */
        var negotiating = true
        var closeRequested = false
        var graceJob: Job? = null
    }

    // Guarded by [mutex].
    private val viewers = LinkedHashMap<String, Viewer>()
    private var track: VideoTrack? = null
    private var released = false

    // Guarded by [frameLock]: the camera thread must never feed a source that is being disposed.
    private val frameLock = Any()
    private var source: VideoSource? = null

    private val _viewerCount = MutableStateFlow(0)
    val viewerCount: StateFlow<Int> = _viewerCount.asStateFlow()

    fun setFrameRateLimit(fps: Int) = limiter.setFps(fps)

    override fun onFrame(image: ImageProxy) {
        if (_viewerCount.value == 0) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (!limiter.accept(now)) return
        val buffer = try {
            converter.convert(image)
        } catch (e: Exception) {
            Log.w(tag, "Dropping frame: conversion failed", e)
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

    /** Answers a viewer's offer. The session ends by [close], or by itself when the viewer is gone. */
    suspend fun open(offerSdp: String): WhepAnswer {
        val id = UUID.randomUUID().toString()
        val gathered = CompletableDeferred<Unit>()

        val viewer = mutex.withLock {
            if (released) throw IOException("The camera is stopping")
            if (viewers.size >= maxViewers) throw TooManyViewersException()
            val factory = PeerFactory.get(appContext)
            val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }
            val pc = factory.createPeerConnection(rtcConfig, observerFor(id, gathered))
                ?: throw IOException("Could not create peer connection")
            Viewer(pc).also {
                viewers[id] = it
                _viewerCount.value = viewers.size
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
                viewer.pc.addTrack(sharedTrack(), listOf("perch"))
            }
            viewer.pc.setLocalDescriptionSuspend(viewer.pc.createAnswerSuspend())
            // Non-trickle: the answer carries every address this phone can be reached on.
            withTimeoutOrNull(ICE_GATHER_TIMEOUT_MS) { gathered.await() }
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
        _viewerCount.value = viewers.size
        viewer.graceJob?.cancel()
        if (viewer.negotiating) viewer.closeRequested = true else runCatching { viewer.pc.dispose() }
        Log.d(tag, "Viewer left, ${viewers.size} watching")
        true
    }

    /** Ends every session, e.g. when the access token changes. */
    suspend fun closeAll() {
        mutex.withLock { viewers.keys.toList() }.forEach { close(it) }
    }

    /** Frees all native memory. Call after the camera stopped handing out frames. */
    suspend fun release() {
        mutex.withLock { released = true }
        closeAll()
        scope.cancel()
        mutex.withLock {
            runCatching { track?.dispose() }
            track = null
            synchronized(frameLock) {
                runCatching { source?.dispose() }
                source = null
            }
        }
        converter.release()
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

    private fun observerFor(id: String, gathered: CompletableDeferred<Unit>) = object : PeerObserverAdapter() {
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }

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
        private const val MAX_BITRATE_BPS = 2_000_000
        private const val ICE_GATHER_TIMEOUT_MS = 2_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val DISCONNECT_GRACE_MS = 8_000L
    }
}

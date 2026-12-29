package com.perch.cam.streaming

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.perch.cam.camera.Brightening
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * One camera analysis stream. The monitor only protects ownership changes.
 * Conversion, native delivery, disposal and waiting all happen outside the monitor.
 */
internal class PublisherFrames<T : Any>(private val releaseConverter: () -> Unit) {
    private var released = false
    private var owner: Any? = null
    private var source: T? = null
    private var busy = false
    private var delivering: T? = null
    private var drained: CompletableDeferred<Unit>? = null

    @Synchronized
    fun start(): Any? {
        if (released) return null
        source = null
        return Any().also { owner = it }
    }

    @Synchronized
    fun owns(run: Any): Boolean = owner === run

    @Synchronized
    fun publish(run: Any, next: T): Boolean {
        if (owner !== run) return false
        source = next
        return true
    }

    @Synchronized
    fun stop() {
        owner = null
        source = null
    }

    fun release() {
        val idle = synchronized(this) {
            if (released) return
            released = true
            stop()
            !busy
        }
        if (idle) releaseConverter()
    }

    fun withFrame(process: (T) -> Unit) {
        val target = synchronized(this) {
            if (busy) return
            val active = source ?: return
            busy = true
            active
        }
        try {
            process(target)
        } finally {
            val cleanup = synchronized(this) {
                busy = false
                released
            }
            if (cleanup) releaseConverter()
        }
    }

    /** Conversion may have outlived stop, release or a replacement session. */
    fun deliver(target: T, send: (T) -> Unit) {
        synchronized(this) {
            if (source !== target) return
            delivering = target
        }
        try {
            send(target)
        } finally {
            val waiter = synchronized(this) {
                delivering = null
                drained.also { drained = null }
            }
            waiter?.complete(Unit)
        }
    }

    /** Only an already admitted native delivery needs to finish before disposal. */
    @Synchronized
    fun detach(target: T): Deferred<Unit>? {
        if (source === target) source = null
        if (delivering !== target) return null
        return drained ?: CompletableDeferred<Unit>().also { drained = it }
    }
}

enum class StreamState { IDLE, CONNECTING, LIVE, RECONNECTING }

data class StreamStatus(val state: StreamState = StreamState.IDLE, val detail: String? = null)

internal enum class WebRtcFailure(val detail: String) {
    PEER_CREATION_FAILED("Cannot create a WebRTC connection. Restart the camera app."),
    MISSING_LOCAL_SDP("WebRTC has no local session description. Restart the camera app."),
    PEER_FAILED("WebRTC connection failed. Check the network and media server."),
    PEER_CLOSED("WebRTC connection closed. Check the media server."),
    PEER_LOST("WebRTC connection lost. Check the network.")
}

internal class WebRtcSessionException(val failure: WebRtcFailure) : IOException(failure.detail)

// Network and WebRTC messages can contain URLs, credentials or the server's answer.
internal fun streamFailureDetail(error: Exception): String = when (error) {
    is CancellationException -> throw error
    is WebRtcSessionException -> error.failure.detail
    is WhipClient.WhipException -> when (val code = error.statusCode) {
        null -> "Check the stream URL. Use http:// or https://."
        200, 201 -> "Empty WHIP answer. Check the media server."
        401, 403 -> "HTTP $code. Check the stream credentials and publish permissions."
        404 -> "HTTP 404. Check the WHIP URL."
        else -> if (code in 100..599) {
            "HTTP $code. Check the WHIP server."
        } else {
            "Invalid HTTP response. Check the WHIP server."
        }
    }
    is UnknownHostException -> "Server name not found. Check the stream URL and network."
    is SocketTimeoutException -> "Stream timed out. Check the network and server."
    is ConnectException -> "Cannot connect. Check the server address and port."
    is SSLException -> "Secure connection failed. Check the server certificate."
    is IOException -> "Stream connection failed. Check the network and WHIP server."
    else -> "Stream failed. Check the stream settings."
}

/**
 * Publishes the camera feed to a media server (MediaMTX) over WebRTC using WHIP.
 *
 * Frames arrive through [onFrame] from the camera analysis stream, so the phone keeps recording
 * and detecting with the same camera session. The publisher reconnects with backoff on its own
 * until [stop] is called.
 */
class WebRTCPublisher(
    context: Context,
    private val scope: CoroutineScope,
    private val whip: WhipClient = WhipClient()
) : FrameSink {

    private val tag = "Perch:WebRTCPublisher"
    private val appContext = context.applicationContext

    private val _status = MutableStateFlow(StreamStatus())
    val status: StateFlow<StreamStatus> = _status.asStateFlow()

    private var job: Job? = null
    private val converter = I420Converter()

    private val frames = PublisherFrames<VideoSource> {
        // The service scope can already be cancelled. Never free native buffers on main.
        CoroutineScope(Dispatchers.IO).launch { converter.release() }
    }

    private val limiter = FrameRateLimiter(StreamConfig.DEFAULT_FPS)

    /** Lowers the sent frame rate, e.g. while the phone is overheating. */
    fun setFrameRateLimit(fps: Int) = limiter.setFps(fps)

    @Synchronized
    fun start(config: StreamConfig) {
        stop()
        val run = frames.start() ?: return
        setFrameRateLimit(config.fps)
        _status.value = StreamStatus(StreamState.CONNECTING)
        job = scope.launch(Dispatchers.IO) { supervise(config, run) }
    }

    @Synchronized
    fun stop() {
        frames.stop()
        job?.cancel()
        job = null
        _status.value = StreamStatus(StreamState.IDLE)
    }

    @Synchronized
    fun release() {
        frames.release()
        stop()
    }

    @Synchronized
    private fun report(run: Any, status: StreamStatus) {
        if (frames.owns(run)) _status.value = status
    }

    override fun onFrame(image: ImageProxy, brighten: Brightening?) {
        frames.withFrame { target ->
            val now = SystemClock.elapsedRealtimeNanos()
            if (!limiter.accept(now)) return@withFrame

            val buffer = try {
                converter.convert(image, brighten)
            } catch (e: Exception) {
                Log.w(tag, "Dropping frame: conversion failed (${e.javaClass.simpleName})")
                return@withFrame
            }
            val frame = VideoFrame(buffer, 0, now)
            try {
                frames.deliver(target) { it.capturerObserver.onFrameCaptured(frame) }
            } finally {
                frame.release()
            }
        }
    }

    private suspend fun supervise(config: StreamConfig, run: Any) {
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            val startedAt = SystemClock.elapsedRealtime()
            val reason = try {
                runSession(config, run)
                WebRtcFailure.PEER_CLOSED.detail
            } catch (e: Exception) {
                val detail = streamFailureDetail(e)
                Log.w(tag, "Stream session ended (${e.javaClass.simpleName}): $detail")
                detail
            } catch (e: LinkageError) {
                // The native WebRTC library failed to load: keep the app alive and retry slowly.
                Log.e(tag, "WebRTC native library unavailable (${e.javaClass.simpleName})")
                "WebRTC is unavailable on this device"
            }

            // A session that stayed up for a while resets the backoff.
            if (SystemClock.elapsedRealtime() - startedAt > STABLE_SESSION_MS) attempt = 0
            attempt++
            report(run, StreamStatus(StreamState.RECONNECTING, reason))
            delay(backoffMs(attempt))
            report(run, StreamStatus(StreamState.CONNECTING, reason))
        }
    }

    private suspend fun runSession(config: StreamConfig, run: Any) {
        val factory = PeerFactory.get(appContext)
        val dropped = CompletableDeferred<WebRtcFailure>()
        val gathered = CompletableDeferred<Unit>()
        var peer: PeerConnection? = null
        // Timers started by native callbacks belong to this session, so they cannot outlive
        // (and touch) a peer connection that has already been disposed.
        val timers = SupervisorJob()
        val sessionScope = CoroutineScope(currentCoroutineContext().minusKey(Job) + timers)

        val observer = object : PeerObserverAdapter() {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                Log.d(tag, "Peer connection state: $state")
                when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED ->
                        if (sessionScope.isActive) report(run, StreamStatus(StreamState.LIVE))
                    PeerConnection.PeerConnectionState.FAILED ->
                        dropped.complete(WebRtcFailure.PEER_FAILED)
                    PeerConnection.PeerConnectionState.CLOSED ->
                        dropped.complete(WebRtcFailure.PEER_CLOSED)
                    PeerConnection.PeerConnectionState.DISCONNECTED ->
                        // Often transient on Wi-Fi roaming; only give up if it does not recover.
                        sessionScope.launch {
                            delay(DISCONNECT_GRACE_MS)
                            if (!dropped.isCompleted &&
                                peer?.connectionState() == PeerConnection.PeerConnectionState.DISCONNECTED
                            ) {
                                dropped.complete(WebRtcFailure.PEER_LOST)
                            }
                        }
                    else -> Unit
                }
            }
        }

        val source = factory.createVideoSource(false)
        var track: VideoTrack? = null
        var resourceUrl: String? = null
        try {
            source.adaptOutputFormat(config.maxWidth, config.maxHeight, config.fps)
            source.capturerObserver.onCapturerStarted(true)
            val video = factory.createVideoTrack("perch-video", source)
            track = video

            val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }
            val pc = factory.createPeerConnection(rtcConfig, observer)
                ?: throw WebRtcSessionException(WebRtcFailure.PEER_CREATION_FAILED)
            peer = pc
            pc.addTransceiver(
                video,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
            )

            val offer = pc.createOfferSuspend()
            pc.setLocalDescriptionSuspend(offer)
            // Non-trickle: wait for the (LAN) candidates so the offer carries them all.
            withTimeoutOrNull(ICE_GATHER_TIMEOUT_MS) { gathered.await() }

            val localSdp = pc.localDescription?.description
                ?: throw WebRtcSessionException(WebRtcFailure.MISSING_LOCAL_SDP)
            val session = withContext(Dispatchers.IO) { whip.publish(config.whipUrl, localSdp, config.credential) }
            resourceUrl = session.resourceUrl

            pc.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.ANSWER, session.answerSdp))
            applyEncoderLimits(pc, config)

            if (!currentCoroutineContext().isActive || !frames.publish(run, source)) return
            throw WebRtcSessionException(dropped.await())
        } finally {
            val delivery = frames.detach(source)
            sessionScope.cancel()
            withContext(NonCancellable) {
                resourceUrl?.let { runCatching { whip.terminate(it, config.credential) } }
                timers.join()
                delivery?.await()
                runCatching { peer?.close() }
                runCatching { peer?.dispose() }
                runCatching { track?.dispose() }
                runCatching { source.dispose() }
            }
        }
    }

    private fun applyEncoderLimits(pc: PeerConnection, config: StreamConfig) {
        val sender = pc.senders.firstOrNull { it.track()?.kind() == "video" } ?: return
        val params = sender.parameters
        params.encodings.forEach {
            it.maxBitrateBps = config.bitrateKbps * 1000
            it.maxFramerate = config.fps
        }
        sender.setParameters(params)
    }

    companion object {
        private const val ICE_GATHER_TIMEOUT_MS = 3_000L
        private const val DISCONNECT_GRACE_MS = 5_000L
        private const val STABLE_SESSION_MS = 30_000L

        /** 1s, 2s, 4s, 8s, then 15s between attempts. */
        fun backoffMs(attempt: Int): Long = minOf(1_000L shl (attempt - 1).coerceIn(0, 4), 15_000L)
    }
}

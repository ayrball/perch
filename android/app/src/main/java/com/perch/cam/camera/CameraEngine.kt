package com.perch.cam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.DynamicRange
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.RecordMode
import com.perch.cam.data.VideoQuality
import com.perch.cam.detection.AlertManager
import com.perch.cam.detection.AnalysisScheduler
import com.perch.cam.detection.Box
import com.perch.cam.detection.DeliveryDetector
import com.perch.cam.detection.DeliveryPreferences
import com.perch.cam.detection.DeliveryScene
import com.perch.cam.detection.DetectedObject
import com.perch.cam.detection.DetectionPreferences
import com.perch.cam.detection.FramePicture
import com.perch.cam.detection.HeatPolicy
import com.perch.cam.detection.MotionDetector
import com.perch.cam.detection.ObjectDetector
import com.perch.cam.detection.ObjectKind
import com.perch.cam.detection.ObjectTracker
import com.perch.cam.detection.PowerProfile
import com.perch.cam.detection.RegionPicker
import com.perch.cam.detection.SoundTarget
import com.perch.cam.detection.Zones
import com.perch.cam.storage.StorageBudget
import com.perch.cam.streaming.FrameSink
import com.perch.cam.streaming.StreamState
import com.perch.cam.util.PermissionHelper
import com.perch.cam.util.RestartBackoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalTime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// CameraX must enforce the limit even if Status events stall.
internal fun recordingOptions(file: File, seconds: Long): FileOutputOptions =
    FileOutputOptions.Builder(file)
        .setDurationLimitMillis(seconds * 1000L)
        .build()

data class CameraEngineState(
    val isInitialized: Boolean = false,
    val isRecording: Boolean = false,
    /** Something happened in the current file, so it will be kept. */
    val isSavingClip: Boolean = false,
    val isStreaming: Boolean = false,
    val streamState: StreamState = StreamState.IDLE,
    val isMotionDetectionActive: Boolean = true,
    val isObjectDetectionActive: Boolean = true,
    /** People, pets and vehicles in view now. */
    val objects: List<DetectedObject> = emptyList(),
    /** It is dark, and the camera works with its night settings. */
    val isNight: Boolean = false,
    val motionDetected: Boolean = false,
    val currentRecordingSeconds: Long = 0L,
    val isFlashlightOn: Boolean = false,
    val isFrontCamera: Boolean = false,
    /** Heat limits recording quality or analysis frequency. */
    val isThermalThrottled: Boolean = false,
    /** The current segment includes sound from the microphone. */
    val isRecordingAudio: Boolean = false,
    /** What the camera really records now; it can be lower than the setting. */
    val actualQuality: VideoQuality? = null,
    /** What this camera says it can record. */
    val supportedQualities: List<VideoQuality> = emptyList(),
    val lastAutoRestart: String? = null,
    val autoRestarts: Int = 0,
    /** Last completed binding attempt. A successful rebind never publishes a temporary failure. */
    val isBound: Boolean = false
) {
    val people: Int get() = objects.count { it.kind == ObjectKind.PERSON }
}

class CameraEngine(
    private val context: Context,
    private val segmentedRecorder: SegmentedRecorder,
    private val alertManager: AlertManager,
    private val preferences: PerchPreferences
) {
    private val tag = "Perch:CameraEngine"
    private val analysisExecutor = Executors.newSingleThreadExecutor { worker ->
        Thread(worker, "Perch-analysis").apply { isDaemon = true }
    }
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var previewUseCase: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var activeRollover: RecordingRollover? = null
    private val _engineState = MutableStateFlow(CameraEngineState())
    val engineState: StateFlow<CameraEngineState> = _engineState.asStateFlow()
    private val activity = RecordingActivity<File>(_engineState, SystemClock::elapsedRealtime)
    private var idleHold = IdleHold<File>()
    private var currentFinalFile: CameraLifetime.FinalFile? = null

    /** When the file being written now began. */
    val currentSegmentStart: Long? get() = activity.current?.startedAtMs

    private val lifetime = CameraLifetime(stopActivity = activity::stop) { wait, retry ->
        val job = coroutineScope.launch {
            delay(wait)
            retry()
        }
        val cancel: () -> Unit = { job.cancel() }
        cancel
    }

    // False while the camera could not be bound (unsupported combo, held by another app).
    private var useCasesBound = false
    private val restartBackoff = RestartBackoff()
    private val recordingStart = RecordingStart(lifetime, restartBackoff) { Log.w(tag, it) }

    // Watchdog inputs. Another app taking the camera can leave CameraX closed or a recorder
    // that "records" without ever receiving a video frame; neither raises an error by itself.
    private var cameraOpen = false
    private val progress = CameraProgress()

    // CameraX retries "camera in use"-type errors on its own, roughly once a second.
    private var cameraRetrying = false
    private var cameraStateLive: LiveData<CameraState>? = null
    private val cameraStateObserver = Observer<CameraState> { state ->
        if (lifetime.released) return@Observer
        val open = state.type == CameraState.Type.OPEN
        if (open != cameraOpen) {
            cameraOpen = open
            val now = SystemClock.elapsedRealtime()
            if (open) progress.onCameraOpen(now) else progress.onCameraClosed(now)
        }
        cameraRetrying = state.error?.code in RECOVERABLE_CAMERA_ERRORS
        state.error?.let { Log.w(tag, "Camera state ${state.type} with error code ${it.code}") }
    }
    private var appliedZoom = preferences.settingsFlow.value.zoom
    private var appliedExposure = preferences.settingsFlow.value.exposure

    // Set when files at a quality kept failing, although the camera had accepted it.
    private var qualityCeiling: VideoQuality? = null
    private var quickFailures = 0
    private var appliedQualityPref: VideoQuality = preferences.settingsFlow.value.videoQuality

    private val options = DetectionPreferences(context)
    private val heatPolicy = HeatPolicy()
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private var batteryHot = false
    @Volatile private var profile = PowerProfile.NORMAL
    private var analysisZones = options.zones

    @Volatile
    var frameSink: FrameSink? = null

    private val scheduler = AnalysisScheduler()

    // Recording waits while retention frees space for the next segment.
    private val recordingDeferred: Boolean get() = lifetime.recordingDeferred
    private val storageBackoff = RestartBackoff(baseMs = 30_000L, maxMs = 10 * 60_000L)

    private val motionDetector = MotionDetector()

    // Detection thread only. Loaded at the first look, so a phone that never looks never loads it.
    private var objectDetector: ObjectDetector? = null
    // Object detection has its own thread: it takes far longer than one camera frame.
    private val detectionExecutor = Executors.newSingleThreadExecutor { worker ->
        // A timeout can remove queued tasks. Close on the detector thread when native work returns.
        Thread({
            try {
                worker.run()
            } finally {
                runCatching { objectDetector?.close() }
                objectDetector = null
            }
        }, "Perch-detection").apply { isDaemon = true }
    }
    private val detecting = AtomicBoolean(false)
    private var detectorTried = false
    private var detectorFailures = 0
    private val detectionPicture = FramePicture()
    private val motionPicture = FramePicture()
    private val tracker = ObjectTracker()
    private val deliveryOptions = DeliveryPreferences(context)
    private val delivery = DeliveryDetector()
    private var deliveryRotation = -1
    private val regionPicker = RegionPicker()
    @Volatile private var trackerStale = false
    @Volatile private var motionBox: Box? = null
    @Volatile private var motionAt = 0L
    @Volatile private var rotation = 0

    private val nightPolicy = NightPolicy()
    private val lightPolicy = LightPolicy()
    @Volatile private var brightening: Brightening? = null
    @Volatile private var exposureMs: Float? = null
    @Volatile private var iso: Int? = null

    /** Fresh confirmed sightings only, on the detection thread. */
    @Volatile var onPeople: ((Int) -> Unit)? = null

    private val exposureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            exposureMs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { it / 1_000_000f }
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
        }
    }

    // A worker can finish after release timed out waiting for it. Check on every state update attempt.
    private inline fun updateFromCallback(change: (CameraEngineState) -> CameraEngineState) {
        _engineState.update { if (lifetime.released) it else change(it) }
    }

    private var currentCameraSelector =
        if (preferences.settingsFlow.value.frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    private var boundLifecycleOwner: LifecycleOwner? = null

    init {
        // Observe settings changes reactively
        coroutineScope.launch {
            preferences.settingsFlow.collect { settings ->
                // A mode change can require a stop even during activity between recording callbacks.
                activeRollover?.failureSince(SystemClock.elapsedRealtime())
                motionDetector.sensitivity = settings.motionSensitivity
                _engineState.update {
                    it.copy(
                        isMotionDetectionActive = settings.motionDetectionEnabled,
                        isObjectDetectionActive = settings.objectDetectionEnabled,
                        objects = if (settings.objectDetectionEnabled) it.objects else emptyList()
                    )
                }
                if (settings.videoQuality != appliedQualityPref && _engineState.value.isInitialized) {
                    qualityCeiling = null
                    requestRebind()
                }
                if (settings.zoom != appliedZoom) { appliedZoom = settings.zoom; applyZoom() }
                if (settings.exposure != appliedExposure) { appliedExposure = settings.exposure; applyExposure() }
            }
        }
    }

    fun initialize(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider? = null,
        onInitialized: (() -> Unit)? = null
    ) {
        lifetime.acquireProviderFuture(
            scope = coroutineScope,
            request = { ProcessCameraProvider.getInstance(context) },
            onFirstFailure = { Log.w(tag, "Camera provider unavailable. Retrying with delays up to 30 seconds.") },
            onSetupFailure = { Log.e(tag, "Camera setup failed after provider acquisition") }
        ) { provider ->
            boundLifecycleOwner = lifecycleOwner
            cameraProvider = provider
            try {
                refreshPower()
            } catch (_: Exception) {
                Log.w(tag, "Initial power update failed. Using current profile.")
            }
            bindCameraUseCases(lifecycleOwner, surfaceProvider)
            if (lifetime.released) return@acquireProviderFuture
            _engineState.update { it.copy(isInitialized = true) }
            startWatchdog()
            try {
                onInitialized?.invoke()
            } catch (_: Exception) {
                Log.e(tag, "Camera initialization callback failed")
            }
            startRecordingIfRequested()
        }
    }

    private var pendingSurfaceProvider: Preview.SurfaceProvider? = null

    fun attachSurfaceProvider(surfaceProvider: Preview.SurfaceProvider?) {
        if (lifetime.released) return
        pendingSurfaceProvider = surfaceProvider
        previewUseCase?.setSurfaceProvider(surfaceProvider)
    }

    /** The user, power profile and camera failure limits all apply. */
    private fun effectiveQuality(): VideoQuality {
        val wanted = minOf(profile.ceiling, preferences.settingsFlow.value.videoQuality)
        return qualityCeiling?.let { minOf(it, wanted) } ?: wanted
    }

    private fun VideoQuality.toCameraX(): Quality = when (this) {
        VideoQuality.UHD -> Quality.UHD
        VideoQuality.QHD -> Quality.QHD
        VideoQuality.FHD -> Quality.FHD
        VideoQuality.HD -> Quality.HD
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun bindCameraUseCases(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider?
    ) {
        if (lifetime.released) return
        val provider = cameraProvider ?: return
        useCasesBound = false
        activity.onRebind()
        try {
            provider.unbindAll()
            appliedQualityPref = preferences.settingsFlow.value.videoQuality

            val providerToUse = surfaceProvider ?: pendingSurfaceProvider
            // 1. Preview (can have null surface provider when UI is hidden)
            previewUseCase = Preview.Builder().build().also {
                if (providerToUse != null) {
                    it.setSurfaceProvider(providerToUse)
                }
            }

            // 2. Image Analysis for motion, object detection and the live stream (YUV_420_888).
            // 720p keeps the stream sharp; motion detection subsamples to a tiny grid anyway.
            val analysisResolution = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                )
                .build()
            val imageAnalysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisResolution)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .also { Camera2Interop.Extender(it).setSessionCaptureCallback(exposureCallback) }
                .build()

            val supported = supportedQualities(provider)
            val bound = bindBest(provider, lifecycleOwner, supported, imageAnalysis)
            cameraStateLive?.removeObserver(cameraStateObserver)
            cameraOpen = false
            cameraRetrying = false
            val bindId = progress.onBind(SystemClock.elapsedRealtime())
            imageAnalysis.setAnalyzer(activity.analyzerExecutor(analysisExecutor)) { imageProxy ->
                processFrame(imageProxy, bindId, activity.frameSession)
            }
            cameraStateLive = camera?.cameraInfo?.cameraState?.also { it.observe(lifecycleOwner, cameraStateObserver) }

            val front = currentCameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA
            val hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
            // The torch turns off when use cases are re-bound; restore it where it still applies.
            val torchWanted = _engineState.value.isFlashlightOn && hasFlash
            camera?.cameraControl?.enableTorch(torchWanted)
            _engineState.update {
                it.copy(isFrontCamera = front, isFlashlightOn = torchWanted, actualQuality = bound, supportedQualities = supported)
            }
            forgetScene()
            useCasesBound = true
            _engineState.update { it.copy(isBound = true) }
            lifetime.cancelBindRetry()
            applyZoom()
            applyExposure()
            Log.d(tag, "Camera use cases bound (front=$front, wanted=${effectiveQuality().label}, bound=${bound.label})")
        } catch (e: Exception) {
            Log.e(tag, "Camera setup failed")
            if (!useCasesBound) {
                _engineState.update { it.copy(isBound = false) }
                lifetime.scheduleBindRetry {
                    lifetime.requestRebind()
                    rebindAndResumeIfRequested()
                }
            }
        }
    }

    private fun supportedQualities(provider: ProcessCameraProvider): List<VideoQuality> {
        val capabilities = Recorder.getVideoCapabilities(provider.getCameraInfo(currentCameraSelector))
        return VideoQuality.entries.filter { capabilities.isQualitySupported(it.toCameraX(), DynamicRange.SDR) }
    }

    /**
     * Android does not promise that recording at a high quality works together with the live view
     * and motion detection. Step down until it does, because a viewer who picks a quality from
     * far away must never end up with a camera that records nothing. Returns what CameraX really
     * records, not what was asked for.
     */
    private fun bindBest(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        supported: List<VideoQuality>,
        imageAnalysis: ImageAnalysis
    ): VideoQuality {
        var last: Exception? = null
        for ((quality, exact) in VideoQuality.bindSteps(effectiveQuality(), supported)) {
            val wanted = quality.toCameraX()
            val selector = if (exact) QualitySelector.from(wanted)
                else QualitySelector.from(wanted, FallbackStrategy.lowerQualityOrHigherThan(wanted))
            for (withPreview in listOf(true, false)) {
                // No custom executor: CameraX's default IO executor keeps encoder/muxer work (and the
                // heavy Finalize step) off the main thread. Our own listener still runs on main.
                val recorder = Recorder.Builder()
                    .setQualitySelector(selector)
                    .setTargetVideoEncodingBitRate(quality.bitrateBps)
                    .build()
                val capture = VideoCapture.withOutput(recorder)
                try {
                    provider.unbindAll()
                    camera = if (withPreview) {
                        provider.bindToLifecycle(lifecycleOwner, currentCameraSelector, previewUseCase, capture, imageAnalysis)
                    } else {
                        provider.bindToLifecycle(lifecycleOwner, currentCameraSelector, capture, imageAnalysis)
                    }
                    videoCapture = capture
                    return capture.resolutionInfo?.cropRect?.let { VideoQuality.ofSize(it.width(), it.height()) } ?: quality
                } catch (e: IllegalArgumentException) {
                    // This combination does not fit the camera. Any other error is for the retry.
                    Log.w(tag, "Camera does not support this use case combination")
                    last = e
                }
            }
        }
        throw last ?: IllegalStateException("No recording quality works")
    }

    private fun startWatchdog() {
        coroutineScope.launch {
            while (true) {
                delay(WATCHDOG_INTERVAL_MS)
                try {
                    watchdogTick()
                    refreshPower()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(tag, "Watchdog error")
                }
            }
        }
    }

    /** Check analysis even when the user has paused recording. */
    private fun watchdogTick() {
        if (!useCasesBound || !_engineState.value.isInitialized) return
        val now = SystemClock.elapsedRealtime()
        val reason = progress.restartReason(
            now, cameraOpen, lifetime.recordingRequested && activeRecording != null,
            recordingDeferred, cameraRetrying, activeRollover?.failureSince(now)
        )
        if (reason == null) {
            // A dropped start needs no rebind and should not wait for the camera repair delay.
            if (cameraOpen && lifetime.recordingRequested && activeRecording == null &&
                !recordingDeferred && progress.recordingOverdue(now)
            ) {
                Log.w(tag, "Continuous recording is on but nothing is recording; restarting")
                startRecordingIfRequested()
            }
            return
        }

        Log.w(tag, "Watchdog re-binding camera: $reason")
        progress.onAutoRestart(reason, now)
        _engineState.update { it.copy(lastAutoRestart = reason, autoRestarts = it.autoRestarts + 1) }
        forceRebind()
    }

    /**
     * Re-binds immediately, without waiting for the current recording to finalize (a stalled
     * recorder may never do so). Whatever the stalled segment wrote is still indexed when its
     * Finalize event eventually arrives.
     */
    private fun forceRebind() {
        if (lifetime.released) return
        if (!tryStopRecording()) Log.w(tag, "Stopping stalled recording failed")
        clearRecording()
        lifetime.requestRebind()
        rebindAndResumeIfRequested()
    }

    /**
     * Re-binds the camera on the next safe moment. If a segment is recording it is stopped
     * cleanly (and saved); the Finalize handler then re-binds and starts the next segment.
     */
    private fun requestRebind() {
        coroutineScope.launch {
            lifetime.requestRebind()
            if (activeRecording != null) {
                if (tryStopRecording()) return@launch // Finalize will rebind.
                Log.e(tag, "Error stopping segment for re-bind")
                clearRecording()
            }
            rebindAndResumeIfRequested()
        }
    }

    private fun rebindAndResumeIfRequested() {
        lifetime.rebindAndResumeIfRequested(
            rebind = {
                rebindIfPending()
                useCasesBound
            },
            recordingActive = { activeRecording != null },
            start = ::startRecordingIfRequested
        )
    }

    private fun rebindIfPending() {
        if (!lifetime.takeRebind()) return
        boundLifecycleOwner?.let { bindCameraUseCases(it, null) }
    }

    /** Called with the latest thermal state; changes take effect on a fresh recording segment. */
    fun setThermalThrottle(throttled: Boolean) {
        coroutineScope.launch {
            batteryHot = throttled
            refreshPower()
        }
    }

    // Main thread. Poll with the watchdog so clock and time zone changes need no receiver.
    private fun refreshPower() {
        val settings = options.read()
        val status = if (settings.adaptive && Build.VERSION.SDK_INT >= 29) {
            runCatching { powerManager?.currentThermalStatus }.getOrNull() ?: 0
        } else 0
        val reading = when {
            batteryHot || status >= PowerManager.THERMAL_STATUS_SEVERE -> PowerProfile.SAVER
            status >= PowerManager.THERMAL_STATUS_MODERATE -> PowerProfile.BALANCED
            else -> PowerProfile.NORMAL
        }
        val heat = heatPolicy.update(SystemClock.elapsedRealtime(), reading)
        val oldQuality = effectiveQuality()
        profile = settings.profile(LocalTime.now().hour, heat)
        _engineState.update { it.copy(isThermalThrottled = heat != PowerProfile.NORMAL) }
        if (useCasesBound && effectiveQuality() != oldQuality) requestRebind()
    }

    private fun processFrame(image: ImageProxy, bindId: Long, source: RecordingActivity.Session?) {
        try {
            val state = _engineState.value
            val throttled = profile == PowerProfile.SAVER
            val now = SystemClock.elapsedRealtime()
            val info = image.imageInfo
            progress.onFrame(bindId, info.timestamp, now)
            rotation = info.rotationDegrees

            // Live stream: converted synchronously, because the frame is closed below.
            frameSink?.onFrame(image, brightening)

            if (scheduler.shouldCheckMotion(now, throttled)) {
                val zones = options.zones
                if (analysisZones != zones) {
                    analysisZones = zones
                    motionBox = null
                    trackerStale = true
                    updateFromCallback { it.copy(objects = emptyList(), motionDetected = false) }
                }
                val result = motionDetector.processYPlane(image, zones)
                adaptToLight(now)
                if (state.isMotionDetectionActive) onMotionResult(now, result, image, source)
            }
            if (analysisZones != 0 && state.isObjectDetectionActive && !detecting.get() &&
                scheduler.shouldScan(now, throttled, state.isMotionDetectionActive)
            ) {
                scanForObjects(now, image, state.isMotionDetectionActive, source)
            }
        } catch (e: Exception) {
            Log.e(tag, "Error analyzing frame")
        } finally {
            image.close()
        }
    }

    private fun onMotionResult(
        now: Long, result: MotionDetector.MotionResult, image: ImageProxy, source: RecordingActivity.Session?
    ) {
        scheduler.onMotionResult(now, result.hasMotion)
        if (result.hasMotion) {
            motionBox = result.region?.let { Box.upright(it, rotation) }
            motionAt = now
            activity.onMotion(source)
            lifetime.ifLive {
                alertManager.onMotion {
                    motionPicture.copyFrom(image, brightening)
                    motionPicture.snapshot()
                }
            }
        }
        if (_engineState.value.motionDetected != result.hasMotion) {
            updateFromCallback { it.copy(motionDetected = result.hasMotion) }
        }
    }

    /** Copies the frame and looks at it on another thread, so the live view stays smooth. */
    private fun scanForObjects(now: Long, image: ImageProxy, motionOn: Boolean, source: RecordingActivity.Session?) {
        detecting.set(true)
        try {
            val zones = analysisZones
            val deliveryZone = deliveryOptions.zone and zones
            detectionPicture.copyFrom(image, brightening)
            val scene = if (deliveryZone == 0) null else {
                val y = image.planes[0]
                DeliveryScene.sample(y.buffer, image.width, image.height, y.rowStride, y.pixelStride, detectionPicture.rotation)
            }
            val motion = motionBox?.takeIf { now - motionAt < MOTION_BOX_MS }
            detectionExecutor.execute {
                try {
                    lookForObjects(now, motion, motionOn, zones, deliveryZone, scene, source)
                    detectorFailures = 0
                } catch (e: Exception) {
                    Log.e(tag, "Object detection failed")
                    // On a phone where it never works, motion detection goes on alone.
                    if (++detectorFailures == DETECTOR_FAILURE_LIMIT) {
                        Log.e(tag, "Object detection is off until Perch starts again")
                        runCatching { objectDetector?.close() }
                        objectDetector = null
                    }
                } finally {
                    detecting.set(false)
                }
            }
        } catch (e: Exception) {
            detecting.set(false)
            throw e
        }
    }

    private fun lookForObjects(
        now: Long, motion: Box?, motionOn: Boolean, zones: Int, deliveryZone: Int, scene: DeliveryScene?,
        source: RecordingActivity.Session?
    ) {
        if (!detectorTried) {
            detectorTried = true
            objectDetector = ObjectDetector.createOrNull(context)
        }
        val detector = objectDetector ?: return
        if (trackerStale || deliveryRotation != detectionPicture.rotation || scene == null) delivery.reset()
        deliveryRotation = detectionPicture.rotation
        if (trackerStale) {
            trackerStale = false
            tracker.clear()
        }
        val region = regionPicker.next(motion, tracker.lastPerson(), detectionPicture.aspect)
        val measured = detector.detect(detectionPicture.crop(region)).map {
            it.copy(box = Box(region.x + it.box.x * region.w, region.y + it.box.y * region.h, it.box.w * region.w, it.box.h * region.h).clipped())
        }
        val found = measured.filter { Zones.includes(zones, it.box.centerX, it.box.centerY) }
        if (trackerStale || options.zones != zones || !_engineState.value.isObjectDetectionActive) return
        // Without motion detection there is nothing to compare with, so everything counts.
        tracker.onDetections(now, region, found, if (motionOn) motion else WHOLE)
        val objects = tracker.current()
        // Only a watched, tracked person can start a visit. Even an unconfirmed person
        // outside the mask can prevent a premature departure decision.
        if (scene != null && deliveryZone == deliveryOptions.zone &&
            delivery.observe(now, deliveryZone, scene, region, measured, objects)
        ) {
            activity.onMotion(source)
            lifetime.ifLive { alertManager.onPossibleDelivery { detectionPicture.snapshot() } }
        }
        val people = objects.count { it.kind == ObjectKind.PERSON }
        val seenNow = objects.count { it.kind == ObjectKind.PERSON && it in found }
        scheduler.onPeople(now, people)
        if (people > 0) activity.onPerson(source, seenNow > 0)
        for (kind in objects.map { it.kind }.distinct()) {
            val moving = motion != null && objects.any { it.kind == kind && motion.intersects(it.box) }
            if (kind == ObjectKind.PERSON || moving || !motionOn) {
                lifetime.ifLive {
                    alertManager.onObjects(kind, objects.count { it.kind == kind }) { detectionPicture.snapshot() }
                }
            }
        }
        if (_engineState.value.objects != objects) updateFromCallback { it.copy(objects = objects) }
        // A retained track can outlive a visitor. Only a fresh sighting can trigger speech.
        lifetime.ifLive { onPeople?.invoke(seenNow) }
    }

    /** Follows the light in the room: night settings, a brighter live view, and the lamp. */
    private fun adaptToLight(now: Long) {
        val settings = preferences.settingsFlow.value
        val light = motionDetector.brightness
        val state = _engineState.value
        val night = if (lightPolicy.isLighting) state.isNight
        else nightPolicy.update(now, settings.nightMode, light.mean, exposureMs, iso)
        brightening = if (night) Brightening.of(light.mean, light.dark, light.bright) else null
        if (night != state.isNight) {
            Log.d(tag, "Night $night (mean=${light.mean}, exposure=$exposureMs ms, iso=$iso)")
            updateFromCallback { it.copy(isNight = night) }
            coroutineScope.launch { applyExposure() }
        }
        lightPolicy.update(now, settings.nightLight, night, state.people > 0, state.isFlashlightOn)?.let { on ->
            coroutineScope.launch { setFlashlight(on) }
        }
    }

    /**
     * Night: collect light for longer, so fewer pictures a second. This also helps the recording.
     * Phones with Android's own Low Light Boost use that.
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyExposure() {
        val cam = camera ?: return
        val night = _engineState.value.isNight
        try {
            val boost = cam.cameraInfo.isLowLightBoostSupported
            if (boost) cam.cameraControl.enableLowLightBoostAsync(night)
            val ranges = Camera2CameraInfo.from(cam.cameraInfo)
                .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            val slow = ranges.filter { it.upper <= 30 }.minWithOrNull(compareBy({ it.lower }, { -it.upper }))
            val options = CaptureRequestOptions.Builder()
            if (night && !boost && slow != null) {
                options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slow)
            }
            Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options.build())

            val exposure = cam.cameraInfo.exposureState
            if (exposure.isExposureCompensationSupported) {
                val step = exposure.exposureCompensationStep.toFloat()
                val extra = if (night) (NIGHT_EXTRA_EV / step).toInt() else 0
                val wanted = preferences.settingsFlow.value.exposure + extra
                cam.cameraControl.setExposureCompensationIndex(
                    wanted.coerceIn(exposure.exposureCompensationRange.lower, exposure.exposureCompensationRange.upper)
                )
            }
        } catch (e: Exception) {
            Log.w(tag, "This camera does not take the exposure settings")
        }
        motionDetector.reset()
    }

    private fun applyZoom() {
        val cam = camera ?: return
        val zoom = cam.cameraInfo.zoomState.value ?: return
        cam.cameraControl.setZoomRatio(preferences.settingsFlow.value.zoom.coerceIn(zoom.minZoomRatio, zoom.maxZoomRatio))
        forgetScene()
    }

    private fun forgetScene() {
        motionDetector.reset()
        motionBox = null
        trackerStale = true
    }

    /** What a viewer can adjust on this camera. */
    data class Limits(val minZoom: Float, val maxZoom: Float, val minExposure: Int, val maxExposure: Int, val hasLight: Boolean)

    /** False while the camera is starting: what it can do is not known then. */
    val isReady: Boolean get() = camera != null

    fun limits(): Limits {
        val info = camera?.cameraInfo ?: return Limits(1f, 1f, 0, 0, false)
        val zoom = info.zoomState.value
        val ev = info.exposureState.takeIf { it.isExposureCompensationSupported }?.exposureCompensationRange
        // Far digital zoom shows only blocks, and is easy to get lost in.
        return Limits(
            zoom?.minZoomRatio ?: 1f, (zoom?.maxZoomRatio ?: 1f).coerceAtMost(10f), ev?.lower ?: 0, ev?.upper ?: 0,
            info.hasFlashUnit()
        )
    }

    /** Focuses and measures light at a point of the upright picture (0..1). */
    fun focusAt(x: Float, y: Float): Boolean {
        val cam = camera ?: return false
        val (sx, sy) = when (rotation) {
            90 -> y to 1f - x
            180 -> 1f - x to 1f - y
            270 -> 1f - y to x
            else -> x to y
        }
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(sx, sy)
        val action = FocusMeteringAction.Builder(point).setAutoCancelDuration(30, TimeUnit.SECONDS).build()
        if (!cam.cameraInfo.isFocusMeteringSupported(action)) return false
        cam.cameraControl.startFocusAndMetering(action)
        return true
    }

    internal fun captureEventClip(): (() -> SoundTarget)? = activity.captureEventClip(lifetime)

    suspend fun observeRecording() {
        lifetime.observeRecording(
            preferences.settingsFlow,
            start = {
                try {
                    startRecordingIfRequested()
                } catch (_: Exception) {
                    Log.e(tag, "Could not start recording after settings update")
                }
            },
            stop = { stopRecording() }
        )
    }

    @SuppressLint("MissingPermission")
    private fun startRecordingIfRequested() {
        if (!lifetime.canStartRecording || activeRecording != null) return
        if (!_engineState.value.isInitialized || !useCasesBound) return
        val capture = videoCapture ?: return

        // Never start a segment that cannot fit: free space first, and wait if that is impossible.
        val settings = preferences.settingsFlow.value
        val plan = StorageBudget.segmentPlan(
            requested = settings.videoQuality,
            bound = _engineState.value.actualQuality ?: return,
            minutes = settings.segmentDurationMinutes
        )
        if (segmentedRecorder.freeBytes() < plan.requiredFreeBytes) {
            makeRoomThenRecord(plan.requiredFreeBytes)
            return
        }

        val startMode = ClipPolicy.effectiveMode(settings)
        val session = idleHold
        val finalFile = CameraLifetime.FinalFile()
        val segment by lazy(LazyThreadSafetyMode.NONE) {
            val now = System.currentTimeMillis()
            Segment(segmentedRecorder.createNextRecordingFile(now, startMode), now, SystemClock.elapsedRealtime())
        }
        var enableAudio = false
        var recordingHandle: Recording? = null
        val rollover = RecordingRollover(
            lifetime,
            ownsRecording = {
                activity.current === segment && recordingHandle != null && activeRecording === recordingHandle
            },
            evaluate = { now, previous ->
                val mode = ClipPolicy.effectiveMode(preferences.settingsFlow.value)
                ClipPolicy.stopRequest(
                    startMode, mode, segment, segment.durationSeconds, plan.durationSeconds, now, previous
                )
            },
            onFirstFailure = { Log.w(tag, "Error stopping segment for rollover") }
        )

        fun onEvent(event: VideoRecordEvent) {
            // A throwing start may still have queued events. Leave its file untouched.
            val handle = recordingHandle ?: return
            when (event) {
                is VideoRecordEvent.Start -> {
                    if (!rollover.acceptsProgress()) return
                    val now = SystemClock.elapsedRealtime()
                    progress.onStatus(event.recordingStats.recordedDurationNanos, now, rollover.failing)
                    _engineState.update { it.copy(isRecording = true, isRecordingAudio = enableAudio) }
                    Log.d(tag, "Recording segment started")
                }
                is VideoRecordEvent.Status -> {
                    val durationSeconds = segment.noteDuration(event.recordingStats.recordedDurationNanos)
                    val now = SystemClock.elapsedRealtime()
                    if (!rollover.onStatus(now, handle::stop)) return
                    progress.onStatus(event.recordingStats.recordedDurationNanos, now, rollover.failing)
                    _engineState.update { it.copy(currentRecordingSeconds = durationSeconds) }
                }
                is VideoRecordEvent.Finalize -> {
                    recordingHandle = null // Ignore any further events for this file, including duplicate Finalize.
                    val durationSec = segment.noteDuration(event.recordingStats.recordedDurationNanos)
                    val failed = event.hasError() && event.error != VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
                    if (failed) Log.e(tag, "Video recording ended with error ${event.error}")
                    if (event.error == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE) {
                        // The next start checks space and frees it, or waits and raises an alert.
                        Log.w(tag, "Recording segment stopped because storage is full")
                    }
                    // Errors such as SOURCE_INACTIVE (camera re-bound or taken by another app)
                    // still leave a playable file; onSegmentCompleted skips empty/missing ones.
                    Log.d(tag, "Recording segment finalized")
                    // Freeze live activity before deciding. Pause already closed its file, and
                    // shutdown captured its last file before detaching the recording handle.
                    val lastFile = currentFinalFile
                    val wasCurrent = activity.current === segment
                    if (wasCurrent) {
                        clearRecording(rollover = !failed && !lifetime.rebindPending)
                    } else if (lastFile === finalFile) {
                        currentFinalFile = null
                    }
                    lifetime.finalizeFile(finalFile, lastFile) { forceKeep ->
                        keepOrDiscard(segment, session, startMode, forceKeep)
                    }
                    if (!wasCurrent || lifetime.released) return
                    if (!recordingStart.canRestartAfterFinalize({ idleHold === session }, ::rebindIfPending)) return
                    val failedFast = failed && durationSec < MIN_HEALTHY_SEGMENT_SECONDS

                    // Auto-start next segment only if continuous recording is still active. A
                    // segment that failed within seconds backs off so a camera that cannot be
                    // opened does not turn into a tight start/fail loop.
                    if (_engineState.value.isInitialized) {
                        quickFailures = if (failedFast) quickFailures + 1 else 0
                        val bound = _engineState.value.actualQuality
                        if (quickFailures == MAX_QUICK_FAILURES && bound != null && bound > VideoQuality.HD) {
                            Log.w(tag, "Recording at ${bound.label} keeps failing; using a lower quality")
                            quickFailures = 0
                            qualityCeiling = VideoQuality.entries[bound.ordinal - 1]
                            lifetime.requestRebind()
                            rebindIfPending()
                            if (useCasesBound && lifetime.recordingRequested && idleHold === session) {
                                startRecordingIfRequested()
                            }
                        } else if (failedFast) {
                            val wait = restartBackoff.onFailure()
                            Log.w(tag, "Segment failed immediately; retrying in ${wait}ms")
                            lifetime.scheduleRetry(wait) {
                                if (activeRecording == null) startRecordingIfRequested()
                            }
                        } else {
                            restartBackoff.onSuccess()
                            startRecordingIfRequested()
                            // A failed start or a storage wait interrupts this rollover.
                            if (activeRecording == null && !lifetime.released) activity.stop()
                        }
                    }
                }
            }
        }

        val newRecording = recordingStart.attempt(
            ownsAttempt = { idleHold === session && activeRecording == null },
            prepare = {
                val options = recordingOptions(segment.file, plan.durationSeconds)
                capture.output.prepareRecording(context, options)
            },
            enableAudio = { pending ->
                if (settings.recordAudio && PermissionHelper.hasAudioPermission(context)) {
                    pending.withAudioEnabled()
                } else null
            },
            start = { pending, audio ->
                enableAudio = audio
                pending.start(ContextCompat.getMainExecutor(context), ::onEvent)
            },
            rebind = {
                if (useCasesBound && videoCapture === capture) {
                    lifetime.requestRebind()
                    rebindIfPending()
                }
            },
            retry = { if (useCasesBound) startRecordingIfRequested() }
        ) ?: return

        // CameraX dispatches events through the main queue after this call returns.
        progress.onRecordingStart(SystemClock.elapsedRealtime())
        currentFinalFile = finalFile
        recordingHandle = newRecording
        activeRecording = newRecording
        activeRollover = rollover
        activity.start(segment, startMode)
    }

    private fun clearRecording(rollover: Boolean = false) {
        activeRecording = null
        activeRollover = null
        progress.onRecordingEnd()
        currentFinalFile = null
        if (rollover) activity.rollover() else activity.stop()
    }

    private fun keepOrDiscard(
        segment: Segment<File>,
        session: IdleHold<File>,
        startMode: RecordMode,
        forceKeep: Boolean
    ) {
        session.onFinished(segment, startMode, forceKeep).applyToFiles(
            save = segmentedRecorder::onSegmentCompleted,
            discard = segmentedRecorder::discard
        )
    }

    private fun makeRoomThenRecord(required: Long) {
        lifetime.startStorage { owner ->
            val job = coroutineScope.launch { cleanUpStorage(owner, required) }
            val cancel: () -> Unit = { job.cancel() }
            cancel
        }
    }

    private suspend fun cleanUpStorage(owner: CameraLifetime.Storage, required: Long) {
        // RetentionManager holds its shared lock until disk work finishes, even on cancellation.
        val ok = try {
            segmentedRecorder.makeRoomForNextSegment(required)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!lifetime.ownsStorage(owner)) return
            Log.e(tag, "Freeing space failed")
            false
        }
        if (!lifetime.ownsStorage(owner)) return
        if (ok) {
            storageBackoff.onSuccess()
        } else {
            val free = segmentedRecorder.freeBytes()
            Log.w(tag, "Not enough space for the next segment ($free free, $required needed)")
            alertManager.onStorageFull(free, required)
            // Keep ownership through the wait so the watchdog cannot retry early.
            delay(storageBackoff.onFailure())
        }
        if (lifetime.finishStorage(owner) && activeRecording == null) startRecordingIfRequested()
    }

    // A rebind can clear both engine fields before the old file's Finalize arrives.
    private fun tryStopRecording(): Boolean =
        currentFinalFile?.tryStop { activeRecording?.stop() } ?: true

    private fun stopRecording(): Boolean {
        // CameraLifetime.pause already closed activity. Keep currentFinalFile for a possible
        // shutdown before Finalize, including a failed stop with no remaining handle.
        idleHold.stop(awaitingFinalFile = activeRecording != null)?.let { segmentedRecorder.discard(it.file) }
        idleHold = IdleHold()
        try {
            val stopped = tryStopRecording()
            if (!stopped) Log.e(tag, "Error stopping recording")
            return stopped
        } finally {
            activeRecording = null
            activeRollover = null
            progress.onRecordingEnd()
        }
    }

    /** For a viewer who sees that something is wrong: closes and opens the camera again. */
    fun restart() {
        coroutineScope.launch { forceRebind() }
    }

    /** Sets the torch; returns false when the active camera has no flash unit (e.g. front camera). */
    fun setFlashlight(on: Boolean): Boolean {
        val cam = camera ?: return false
        if (!cam.cameraInfo.hasFlashUnit()) return false
        cam.cameraControl.enableTorch(on)
        _engineState.update { it.copy(isFlashlightOn = on) }
        motionDetector.reset() // the light changes everything the camera sees
        return true
    }

    fun toggleFlashlight() {
        setFlashlight(!_engineState.value.isFlashlightOn)
    }

    fun switchCamera() {
        if (lifetime.released) return
        val provider = cameraProvider ?: return
        val target = if (currentCameraSelector == CameraSelector.DEFAULT_BACK_CAMERA) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
        if (!provider.hasCamera(target)) {
            Log.w(tag, "Requested camera is not available on this device")
            return
        }
        currentCameraSelector = target
        preferences.updateSettings {
            it.copy(frontCamera = target == CameraSelector.DEFAULT_FRONT_CAMERA, zoom = 1f, exposure = 0)
        }
        requestRebind()
    }

    /** Mirrors the publisher's connection state into the UI state. */
    fun onStreamStateChanged(state: StreamState) {
        updateFromCallback { it.copy(streamState = state, isStreaming = state == StreamState.LIVE) }
    }

    fun release() {
        lifetime.shutdownCamera(
            finalFile = currentFinalFile,
            detach = {
                frameSink = null
                onPeople = null
                useCasesBound = false
                boundLifecycleOwner = null
                pendingSurfaceProvider = null
                coroutineScope.cancel()
            },
            stopRecording = ::stopRecording,
            removeObserver = { cameraStateLive?.removeObserver(cameraStateObserver) },
            unbind = { cameraProvider?.unbindAll() },
            clearReferences = {
                cameraStateLive = null
                cameraProvider = null
                camera = null
                previewUseCase = null
                videoCapture = null
                activeRecording = null
                activeRollover = null
                cameraOpen = false
                cameraRetrying = false
            },
            analysis = analysisExecutor,
            detection = detectionExecutor,
            resetState = {
                activity.stop()
                _engineState.value = CameraEngineState(isMotionDetectionActive = false, isObjectDetectionActive = false)
            },
            warn = { step -> Log.w(tag, "Camera shutdown failed at $step") }
        )
    }

    private companion object {
        const val DETECTOR_FAILURE_LIMIT = 20
        const val WATCHDOG_INTERVAL_MS = 5_000L

        // CameraState.StateError: MAX_CAMERAS_IN_USE, CAMERA_IN_USE, OTHER_RECOVERABLE_ERROR
        val RECOVERABLE_CAMERA_ERRORS = setOf(1, 2, 3)
        const val MIN_HEALTHY_SEGMENT_SECONDS = 2L
        const val MAX_QUICK_FAILURES = 3

        const val MOTION_BOX_MS = 2_000L
        const val NIGHT_EXTRA_EV = 1f
        val WHOLE = Box(0f, 0f, 1f, 1f)
    }
}

package com.perch.cam.service

import com.perch.cam.camera.CameraEngineState
import com.perch.cam.data.PerchSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

internal enum class CameraStatus(val label: String) {
    PAUSED("Recording is paused"),
    STARTING("Starting camera"),
    UNAVAILABLE("Camera unavailable. Not recording."),
    NOT_RECORDING("Not recording"),
    BOUND("Monitoring");

    // A screen redraw or notification refresh can precede the observer's next update.
    fun forDisplay(s: PerchSettings, camera: CameraEngineState): CameraStatus {
        if (this != NOT_RECORDING) return this
        val live = phase(s, camera)
        return if (live == BOUND && !camera.isRecording) this else live
    }
}

private fun phase(s: PerchSettings, camera: CameraEngineState) = when {
    !s.continuousRecording -> CameraStatus.PAUSED
    camera.isBound && camera.isInitialized && camera.actualQuality != null -> CameraStatus.BOUND
    else -> CameraStatus.STARTING
}

/** One observer per foreground service. Only bound cameras track gaps between recordings. */
internal class CameraStartup(
    private val settings: StateFlow<PerchSettings>,
    private val engine: StateFlow<CameraEngineState>
) {
    private val current = MutableStateFlow(phase(settings.value, engine.value))
    val status = current.asStateFlow()

    // The observer can lag behind a pause or a successful bind.
    fun unavailable(s: PerchSettings, camera: CameraEngineState): Boolean =
        status.value == CameraStatus.UNAVAILABLE && !camera.isRecording &&
            phase(s, camera) == CameraStatus.STARTING

    fun recordingGap(s: PerchSettings, camera: CameraEngineState): Boolean =
        status.value.forDisplay(s, camera) == CameraStatus.NOT_RECORDING

    private val recordingAnnounced = MutableStateFlow(false)

    fun onMonitoringPosted() {
        recordingAnnounced.value = false
    }

    suspend fun observe(changed: () -> Unit) {
        fun publish(next: CameraStatus, recording: Boolean = false) {
            // Keep the first recording refresh, but ignore short gaps between segments.
            val refresh = recording && !recordingAnnounced.value
            if (recording || next != CameraStatus.BOUND) recordingAnnounced.value = recording
            if (current.value == next && !refresh) return
            current.value = next
            changed()
        }

        try {
            combine(settings, engine, recordingAnnounced) { s, camera, announced ->
                val state = phase(s, camera)
                val recording = state == CameraStatus.BOUND && camera.isRecording
                // Even a gap too short for the observer can appear in a notification.
                // Posting Monitoring during an observed gap must not restart its timer.
                Triple(state, recording, recording && !announced)
            }.distinctUntilChanged().collectLatest { (state, recording) ->
                publish(state, recording)
                when (state) {
                    CameraStatus.STARTING -> {
                        delay(30_000)
                        if (phase(settings.value, engine.value) == state) publish(CameraStatus.UNAVAILABLE)
                    }
                    CameraStatus.BOUND -> if (!recording) {
                        delay(60_000)
                        val camera = engine.value
                        if (phase(settings.value, camera) == state && !camera.isRecording) {
                            publish(CameraStatus.NOT_RECORDING)
                        }
                    }
                    else -> Unit
                }
            }
        } finally {
            // A stopped service can remain bound to the activity. Do not post another notification.
            current.value = phase(settings.value, engine.value)
        }
    }
}

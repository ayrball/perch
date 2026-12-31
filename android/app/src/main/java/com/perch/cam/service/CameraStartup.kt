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
import kotlinx.coroutines.flow.first

internal enum class CameraStatus(val label: String) {
    PAUSED("Recording is paused"),
    STARTING("Starting camera"),
    UNAVAILABLE("Camera unavailable. Not recording."),
    BOUND("Monitoring")
}

/** One observer per foreground service. Only a change of request or binding resets the wait. */
internal class CameraStartup(
    private val settings: StateFlow<PerchSettings>,
    private val engine: StateFlow<CameraEngineState>
) {
    private fun phase(s: PerchSettings, camera: CameraEngineState) = when {
        !s.continuousRecording -> CameraStatus.PAUSED
        camera.isBound && camera.isInitialized && camera.actualQuality != null -> CameraStatus.BOUND
        else -> CameraStatus.STARTING
    }

    private val current = MutableStateFlow(phase(settings.value, engine.value))
    val status = current.asStateFlow()

    // The observer can lag behind a pause or a successful bind.
    fun unavailable(s: PerchSettings, camera: CameraEngineState): Boolean =
        status.value == CameraStatus.UNAVAILABLE && !camera.isRecording &&
            phase(s, camera) == CameraStatus.STARTING

    suspend fun observe(changed: () -> Unit) {
        fun publish(next: CameraStatus) {
            if (current.value == next) return
            current.value = next
            changed()
        }

        combine(settings, engine, ::phase).distinctUntilChanged().collectLatest { state ->
            val waitForRecording = state == CameraStatus.BOUND && !engine.value.isRecording
            publish(state)
            when (state) {
                CameraStatus.STARTING -> {
                    delay(30_000)
                    if (phase(settings.value, engine.value) == state) publish(CameraStatus.UNAVAILABLE)
                }
                CameraStatus.BOUND -> {
                    // Refresh once when recording begins, never on subsequent segment boundaries.
                    if (waitForRecording) {
                        engine.first { it.isRecording }
                        if (phase(settings.value, engine.value) == state) changed()
                    }
                }
                else -> Unit
            }
        }
    }
}

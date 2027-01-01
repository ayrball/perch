package com.perch.cam.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

// Closing calls and the microphone must outlive serviceScope cancellation.
internal fun launchWhepRelease(
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    warn: () -> Unit,
    release: suspend () -> Unit
) = CoroutineScope(dispatcher).launch {
    try {
        release()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        warn()
    }
}

internal enum class ShutdownReason { OWNER_STOP, FOREGROUND_DENIED, DESTROY }

// Main thread. Stop and onDestroy can reach the same instance, including through the listener.
internal class RecordingShutdown(
    private val markCleanStop: () -> Unit,
    private val cancelTimer: () -> Unit,
    private val stopAway: () -> Unit,
    private val clearFamily: () -> Unit,
    private val stopControl: () -> Unit,
    private val stopSiren: () -> Unit,
    private val releaseSpeaker: () -> Unit,
    private val releaseCamera: () -> Unit,
    private val releaseAlerts: () -> Unit,
    private val releasePublisher: () -> Unit,
    private val scheduleWhepRelease: () -> Unit,
    private val releaseWakeLock: () -> Unit,
    private val stopBattery: () -> Unit,
    private val stopLifecycle: () -> Unit,
    private val cancelScope: () -> Unit,
    private val resetVolume: () -> Unit,
    private val notifyListener: () -> Unit,
    private val removeForeground: () -> Unit,
    private val stopSelf: () -> Unit,
    private val warn: (String) -> Unit
) {
    @Volatile // The microphone worker also checks this before sending sound alerts.
    var started = false
        private set

    private fun attempt(step: String, action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            warn(step)
        }
    }

    fun run(reason: ShutdownReason) {
        if (started) return
        started = true
        if (reason == ShutdownReason.OWNER_STOP) attempt("clean stop", markCleanStop)
        attempt("timer", cancelTimer)
        attempt("away", stopAway)
        attempt("family", clearFamily)
        attempt("control", stopControl)
        attempt("siren", stopSiren)
        attempt("speaker", releaseSpeaker)
        attempt("camera", releaseCamera)
        attempt("alerts", releaseAlerts)
        // Both streams protect in-flight frames. A camera failure must not leave calls live.
        attempt("publisher", releasePublisher)
        attempt("WHEP launch", scheduleWhepRelease)
        attempt("wake lock", releaseWakeLock)
        attempt("battery", stopBattery)
        attempt("lifecycle", stopLifecycle)
        attempt("scope", cancelScope)
        attempt("volume", resetVolume)
        attempt("listener", notifyListener)
        if (reason == ShutdownReason.OWNER_STOP) attempt("foreground", removeForeground)
        if (reason != ShutdownReason.DESTROY) attempt("stopSelf", stopSelf)
    }
}

package com.perch.cam.camera

import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Main thread. Each failed step makes the last clip unsafe to discard. */
internal fun CameraLifetime.shutdownCamera(
    finalFile: CameraLifetime.FinalFile?,
    detach: () -> Unit,
    stopRecording: () -> Boolean,
    removeObserver: () -> Unit,
    unbind: () -> Unit,
    clearReferences: () -> Unit,
    analysis: ExecutorService,
    detection: ExecutorService,
    resetState: () -> Unit,
    warn: (String) -> Unit
) {
    if (!release()) return
    var complete = true
    fun attempt(step: String, action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            complete = false
            warn(step)
        }
    }

    fun drain(name: String, executor: ExecutorService) {
        var done = false
        attempt(name) {
            executor.shutdown()
            done = executor.awaitTermination(2, TimeUnit.SECONDS)
            if (!done) warn("$name timeout")
        }
        if (!done) {
            complete = false
            attempt("$name cancellation") { executor.shutdownNow() }
        }
    }

    attempt("detach", detach)
    attempt("recording") { if (!stopRecording()) complete = false }
    attempt("observer", removeObserver)
    attempt("unbind", unbind)
    clearReferences()

    // Analysis can still submit detection work. Native detector cleanup stays on its worker.
    drain("analysis", analysis)
    drain("detection", detection)
    resetState()
    // Keep the same handoff for a CameraX Finalize that arrives after release returns.
    attempt("final clip") { finalFile?.onDrained(complete) }
}

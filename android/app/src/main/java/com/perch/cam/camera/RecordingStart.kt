package com.perch.cam.camera

import com.perch.cam.util.RestartBackoff
import kotlinx.coroutines.CancellationException

/** Main thread only. Publish the segment only after start returns a handle. */
internal class RecordingStart(
    private val lifetime: CameraLifetime,
    private val backoff: RestartBackoff,
    private val warn: (String) -> Unit
) {
    private var failures = 0

    /** A segment can still own its file after a pause has retired its session. */
    fun canRestartAfterFinalize(ownsSession: () -> Boolean, rebindIfPending: () -> Unit): Boolean {
        if (!ownsSession() || lifetime.released) return false
        rebindIfPending()
        return ownsSession() && lifetime.recordingRequested
    }

    fun <P : Any, R : Any> attempt(
        ownsAttempt: () -> Boolean,
        prepare: () -> P,
        enableAudio: (P) -> P?,
        start: (P, Boolean) -> R,
        rebind: () -> Unit,
        retry: () -> Unit
    ): R? {
        fun live() = lifetime.recordingRequested && !lifetime.retryPending &&
            !lifetime.storagePending && ownsAttempt()

        if (!live()) return null
        val handle = try {
            var pending = prepare()
            if (!live()) return null
            val audio = try {
                enableAudio(pending)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The failed call may have mutated pending. Never start that object.
                warn("Recording audio unavailable. Trying video only.")
                if (!live()) return null
                pending = prepare()
                null
            }
            if (!live()) return null
            start(audio ?: pending, audio != null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (live()) {
                warn("Recording start failed. Retrying.")
                failures++
                val shouldRebind = failures % 3 == 0
                lifetime.scheduleRetry(backoff.onFailure()) {
                    if (!live()) return@scheduleRetry
                    if (shouldRebind) rebind()
                    // Binding can synchronously notify observers that stop or replace this session.
                    if (live()) retry()
                }
            }
            return null
        }
        // Only a healthy Finalize resets the shared delay, as a handle can fail immediately.
        failures = 0
        return handle
    }
}

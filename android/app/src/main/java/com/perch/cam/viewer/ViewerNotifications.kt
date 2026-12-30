package com.perch.cam.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Event notifications must reach AlertDelivery on failure so it can retry them. */
internal object ViewerNotifications {
    fun optional(action: () -> Unit) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Android can refuse a notification while monitoring still works.
        }
    }

    suspend fun clearWarning(pending: Job?, grace: AlertWarningGrace, remove: () -> Unit) {
        pending?.cancel()
        grace.finishAttempt()
        pending?.join()
        remove()
    }

    suspend fun offline(grace: AlertWarningGrace, post: () -> Unit) {
        repeat(2) { attempt ->
            if (attempt > 0) delay(30_000)
            grace.awaitCurrentAttempt()
            currentCoroutineContext().ensureActive()
            try {
                post()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                return
            } catch (_: Exception) {
                // Retry once in this job so recovery can cancel both attempts.
            }
        }
    }

    fun start(foreground: () -> Unit, blocked: () -> Unit, stop: () -> Unit, cancelResume: () -> Unit): Boolean {
        try {
            foreground()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            try {
                optional(blocked)
            } finally {
                stop()
            }
            return false
        }
        optional(cancelResume)
        return true
    }

    fun shutdown(clearOffline: () -> Unit, release: () -> Unit, cancelStatus: () -> Unit) {
        try {
            optional(clearOffline)
        } finally {
            release()
        }
        optional(cancelStatus)
    }
}

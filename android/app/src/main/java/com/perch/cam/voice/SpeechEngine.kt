package com.perch.cam.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Speaker serializes acquisition on the main thread. Release can interrupt the readiness wait. */
internal class SpeechEngine<T : Any>(
    private val stopEngine: (T) -> Unit,
    private val shutdownEngine: (T) -> Unit,
    private val warn: (String) -> Unit
) {
    private var active: T? = null
    private var pending: CompletableDeferred<Boolean>? = null
    private var released = false

    suspend fun acquire(create: (CompletableDeferred<Boolean>) -> T, configure: (T) -> Unit): T? {
        if (released) return null
        active?.let { return it }
        val ready = CompletableDeferred<Boolean>()
        val created = create(ready)
        var adopted = false
        try {
            pending = ready
            if (released) return null
            val available = withTimeoutOrNull(8_000L) { ready.await() }
            if (released) return null
            if (available != true) {
                warn("This phone has no voice installed")
                return null
            }
            configure(created)
            currentCoroutineContext().ensureActive()
            if (released) return null
            active = created
            adopted = true
            return created
        } finally {
            pending = null
            if (!adopted) shutdown(created)
        }
    }

    fun stop() {
        active?.let { stop(it) }
    }

    fun release() {
        if (released) return
        released = true
        pending?.complete(false)
        val engine = active ?: return
        active = null
        stop(engine)
        shutdown(engine)
    }

    private fun stop(engine: T) {
        try {
            stopEngine(engine)
        } catch (e: Exception) {
            warn("Could not stop speech")
        }
    }

    private fun shutdown(engine: T) {
        try {
            shutdownEngine(engine)
        } catch (e: Exception) {
            warn("Could not shut down speech")
        }
    }
}

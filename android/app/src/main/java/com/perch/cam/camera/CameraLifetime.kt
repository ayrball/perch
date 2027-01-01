package com.perch.cam.camera

import com.perch.cam.data.PerchSettings
import com.perch.cam.detection.SoundTarget
import com.perch.cam.util.RestartBackoff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Main-thread camera ownership. The scheduler returns a function that cancels the delayed task. */
internal class CameraLifetime(
    private val stopActivity: (drain: Boolean) -> Unit = {},
    private val schedule: (Long, () -> Unit) -> () -> Unit
) {
    @Volatile
    var released = false
        private set
    @Volatile
    var recordingRequested = false
        private set
    var rebindPending = false
        private set

    /** Main thread. Either CameraX or the workers can finish first. Only the last file waits. */
    class FinalFile {
        private var complete: Boolean? = null
        private var finish: ((Boolean) -> Unit)? = null
        private var finalized = false
        private var stopping = false
        var stopFailed = false
            private set

        // Pause can clear the recording handle before shutdown sees this file.
        fun tryStop(stop: () -> Unit): Boolean {
            stopping = true
            return try {
                stop()
                true
            } catch (_: Exception) {
                stopFailed = true
                false
            } finally {
                stopping = false
                deliver()
            }
        }

        fun onFinalize(waitForDrain: Boolean = true, saveOrDiscard: (forceKeep: Boolean) -> Unit) {
            if (finalized) return
            finalized = true
            finish = saveOrDiscard
            if (!waitForDrain && complete == null) complete = true
            deliver()
        }

        fun onDrained(complete: Boolean) {
            if (this.complete != null) return
            this.complete = complete
            deliver()
        }

        private fun deliver() {
            // A callback inside stop must wait for its success or failure.
            if (stopping) return
            val drained = complete ?: return
            val action = finish ?: return
            finish = null
            action(stopFailed || !drained)
        }
    }

    /** Only the last file belongs to shutdown. Older callbacks still finish their own files. */
    fun finalizeFile(file: FinalFile, lastFile: FinalFile?, saveOrDiscard: (Boolean) -> Unit) {
        file.onFinalize(waitForDrain = released && file === lastFile, saveOrDiscard = saveOrDiscard)
    }

    private class Retry {
        var cancel: (() -> Unit)? = null
    }

    private var providerStarted = false
    private var providerOwner: Retry? = null

    /** Poll on the engine's main scope. A shared CameraX future must never own an engine callback. */
    fun <T : Any> acquireProviderFuture(
        scope: CoroutineScope,
        request: () -> Future<T>,
        onFirstFailure: () -> Unit,
        onSetupFailure: () -> Unit,
        ready: (T) -> Unit
    ) {
        var pending: Future<T>? = null
        var replacementsLeft = 2

        suspend fun poll(): T? {
            // Accept a success during backoff before replacing a stalled request.
            val future = pending?.takeIf { it.isDone } ?: request()
            pending = null
            if (replacementsLeft > 0) {
                val done = withTimeoutOrNull(30_000L) {
                    while (!future.isDone) delay(100L)
                    true
                }
                if (done == null) {
                    replacementsLeft--
                    pending = future
                    return null
                }
            } else {
                // After the last replacement keep watching for a very late result.
                while (!future.isDone) delay(1_000L)
            }
            return future.get(0L, TimeUnit.MILLISECONDS)
        }

        acquireProvider<T>(
            request = { complete ->
                val owner = checkNotNull(providerOwner)
                val job = scope.launch {
                    val result = try {
                        poll()
                    } catch (_: Exception) {
                        // A cancelled future is a normal failure. Engine cancellation ends the poll.
                        ensureActive()
                        null
                    }
                    complete(result)
                }
                owner.cancel = { job.cancel() }
            },
            onFirstFailure = onFirstFailure,
            onSetupFailure = onSetupFailure,
            ready = ready
        )
    }

    /** One provider per engine. Both the future and the timer complete on the main thread. */
    fun <T : Any> acquireProvider(
        request: ((T?) -> Unit) -> Unit,
        onFirstFailure: () -> Unit,
        onSetupFailure: () -> Unit,
        ready: (T) -> Unit
    ) {
        if (released || providerStarted) return
        providerStarted = true
        val backoff = RestartBackoff()
        var reported = false

        fun attempt() {
            val owner = Retry()
            providerOwner = owner
            fun complete(provider: T?) {
                if (released || providerOwner !== owner) return
                if (provider != null) {
                    providerOwner = null
                    // Setup is terminal, even when the future completes inline.
                    try {
                        ready(provider)
                    } catch (_: Exception) {
                        onSetupFailure()
                    }
                    return
                }
                // Even a cached failed future must wait. Retire its callback immediately.
                val timer = Retry()
                providerOwner = timer
                if (!reported) {
                    reported = true
                    onFirstFailure()
                }
                timer.cancel = schedule(backoff.onFailure()) {
                    if (!released && providerOwner === timer) attempt()
                }
            }
            try {
                request(::complete)
            } catch (_: Exception) {
                complete(null)
            }
        }
        attempt()
    }

    // Preview recovery continues while recording is paused. Keep the first deadline.
    private var bindRetry: Retry? = null

    fun scheduleBindRetry(rebind: () -> Unit) {
        if (released || bindRetry != null) return
        val owner = Retry()
        bindRetry = owner
        owner.cancel = schedule(5_000L) {
            if (bindRetry === owner && !released) {
                bindRetry = null
                rebind()
            }
        }
    }

    fun cancelBindRetry() {
        val pending = bindRetry
        bindRetry = null
        pending?.cancel?.invoke()
    }

    @Volatile private var retry: Retry? = null
    val retryPending: Boolean get() = retry != null

    class Storage internal constructor() {
        internal var cancel: (() -> Unit)? = null
    }

    @Volatile private var storage: Storage? = null
    val storagePending: Boolean get() = storage != null

    /** The microphone worker can report a sound only while the same recording wait is active. */
    fun captureSoundWait(): (() -> SoundTarget)? {
        if (released || !recordingRequested) return null
        val owner = retry ?: storage ?: return null
        return {
            if (!released && recordingRequested && (retry === owner || storage === owner)) {
                SoundTarget.GAP
            } else SoundTarget.STALE
        }
    }

    fun startStorage(launch: (Storage) -> () -> Unit) {
        if (!recordingRequested || storagePending || retryPending) return
        val owner = Storage()
        storage = owner
        owner.cancel = launch(owner)
    }

    fun ownsStorage(owner: Storage): Boolean = storage === owner && recordingRequested && !released

    fun finishStorage(owner: Storage): Boolean {
        if (!ownsStorage(owner)) return false
        storage = null
        return true
    }

    /** Workers still mark the last segment while draining. Only live results may notify others. */
    inline fun ifLive(effect: () -> Unit) {
        if (!released) effect()
    }

    fun requestRebind() {
        if (!released) rebindPending = true
    }

    fun takeRebind(): Boolean {
        if (!rebindPending) return false
        rebindPending = false
        return true
    }

    val recordingDeferred: Boolean get() = storagePending || retryPending

    val canStartRecording: Boolean get() = !released && recordingRequested && !recordingDeferred

    fun rebindAndResumeIfRequested(
        rebind: () -> Boolean,
        recordingActive: () -> Boolean,
        start: () -> Unit
    ) {
        // Binding can change the recording state. Check it after preview recovery.
        if (released || !rebind()) return
        if (canStartRecording && !recordingActive()) start()
    }

    /** Only this collector issues recording commands. Recovery never samples settings between emissions. */
    suspend fun observeRecording(settings: Flow<PerchSettings>, start: () -> Unit, stop: () -> Unit) {
        settings.map { it.continuousRecording }.distinctUntilChanged().collect { enabled ->
            if (released) return@collect
            if (enabled) {
                resume()
                start()
            } else {
                pause()
                stop()
            }
        }
    }

    fun resume() {
        if (!released) recordingRequested = true
    }

    fun scheduleRetry(delayMs: Long, restart: () -> Unit) {
        if (!recordingRequested || retryPending || storagePending) return
        val owner = Retry()
        retry = owner
        owner.cancel = schedule(delayMs) {
            // A cancelled task may arrive after a pause, resume and another failure.
            if (retry === owner && recordingRequested && !released) {
                retry = null
                restart()
            }
        }
    }

    fun pause() {
        // Close the file to workers before cancelling tasks or asking CameraX to stop.
        // Only full shutdown waits for pending analysis and detection results.
        stopActivity(released)
        recordingRequested = false
        val pending = retry
        retry = null
        val cleanup = storage
        storage = null
        pending?.cancel?.invoke()
        cleanup?.cancel?.invoke()
    }

    /** Only the first caller may tear down the shared camera provider. */
    fun release(): Boolean {
        if (released) return false
        released = true
        val pending = providerOwner
        providerOwner = null
        pending?.cancel?.invoke()
        cancelBindRetry()
        rebindPending = false
        pause()
        return true
    }
}

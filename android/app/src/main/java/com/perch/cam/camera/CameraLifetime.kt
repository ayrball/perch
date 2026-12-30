package com.perch.cam.camera

/** Main-thread camera ownership. The scheduler returns a function that cancels the delayed task. */
internal class CameraLifetime(
    private val schedule: (Long, () -> Unit) -> () -> Unit
) {
    @Volatile
    var released = false
        private set
    var recordingRequested = false
        private set
    var rebindPending = false
        private set

    /** Main thread. Either CameraX or the workers can finish first. Only the last file waits. */
    class FinalFile {
        private var complete: Boolean? = null
        private var finish: ((Boolean) -> Unit)? = null
        private var finalized = false

        fun onFinalize(saveOrDiscard: (forceKeep: Boolean) -> Unit) {
            if (finalized) return
            finalized = true
            finish = saveOrDiscard
            deliver()
        }

        fun onDrained(complete: Boolean) {
            if (this.complete != null) return
            this.complete = complete
            deliver()
        }

        private fun deliver() {
            val drained = complete ?: return
            val action = finish ?: return
            finish = null
            action(!drained)
        }
    }

    private class Retry {
        var cancel: (() -> Unit)? = null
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

    private var retry: Retry? = null
    val retryPending: Boolean get() = retry != null

    class Storage internal constructor() {
        internal var cancel: (() -> Unit)? = null
    }

    private var storage: Storage? = null
    val storagePending: Boolean get() = storage != null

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

    fun rebindAndResumeIfRequested(
        rebind: () -> Boolean,
        recordingActive: () -> Boolean,
        start: () -> Unit
    ) {
        // Binding can change the recording state. Check it after preview recovery.
        if (released || !rebind()) return
        if (recordingRequested && !recordingDeferred && !recordingActive()) start()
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
        cancelBindRetry()
        rebindPending = false
        pause()
        return true
    }
}

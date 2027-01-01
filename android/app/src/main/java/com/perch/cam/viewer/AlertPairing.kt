package com.perch.cam.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

/** Reference equality distinguishes two grants even if their credentials are identical. */
internal class AlertAccess(val id: String)

/** Resolve mutable details only while this watcher still owns the same access. */
internal class AlertPairing(
    private val access: AlertAccess,
    private val snapshots: StateFlow<CameraSnapshot>,
    private val enabled: () -> Boolean
) {
    val id: String get() = access.id

    fun current(): PairedCamera {
        val camera = snapshots.value.resolve(access) ?: throw CancellationException("Alert pairing changed")
        // A brief off/on can disappear from StateFlow. Let the connection loop retry in that case.
        if (!enabled()) throw IOException("Viewer alerts disabled")
        return camera
    }

    suspend fun <T> fetchSnapshot(cameraId: String, fetch: suspend () -> T): T {
        if (cameraId != id) throw CancellationException("Unexpected event camera")
        current()
        return fetch()
    }

    suspend fun saveSeen(eventId: Long, save: (Long) -> Unit) {
        val coroutine = currentCoroutineContext()
        commit {
            coroutine.ensureActive()
            save(eventId)
        }
    }

    // Only synchronous side effects belong here. Never hold the monitor across a fetch.
    fun commit(action: (PairedCamera) -> Unit) = synchronized(ViewerAlertPrivacy) {
        action(current())
    }
}

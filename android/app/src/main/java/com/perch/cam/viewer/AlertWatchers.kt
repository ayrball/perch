package com.perch.cam.viewer

import com.perch.cam.data.PerchSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Service starts request another check. Only the collector changes the running jobs. */
internal class AlertWatchers(
    private val scope: CoroutineScope,
    private val snapshots: StateFlow<CameraSnapshot>,
    private val settings: StateFlow<PerchSettings>,
    private val remove: (String) -> Unit,
    private val count: (Int) -> Unit,
    private val stop: (Int) -> Unit,
    private val watch: suspend (AlertPairing, Boolean) -> Unit
) {
    private class Running(val access: AlertAccess, val remote: Boolean, val job: Job)

    private val running = mutableMapOf<String, Running>()
    private val starts = MutableStateFlow(0)
    private var observer: Job? = null

    // Android calls onStartCommand on the main thread.
    fun start(startId: Int) {
        starts.value = startId
        if (observer?.isActive == true) return
        observer = scope.launch {
            // Keep the ID from before reconciliation, even if another start arrives during join.
            combine(snapshots, settings, starts) { _, _, id -> id }.collect { reconcile(it) }
        }
    }

    private suspend fun reconcile(startId: Int) {
        var removed = false
        while (true) {
            val options = settings.value
            val remote = options.remoteAlerts
            val wanted = if (options.wantsViewerAlerts) snapshots.value.access else emptyMap()
            val stale = running.filter { (id, active) ->
                // Live-only cameras finish normally. Leave them alone on duplicate starts.
                active.access !== wanted[id] || active.remote != remote || active.job.isCancelled
            }
            if (stale.isEmpty()) {
                if (!removed && running.size == wanted.size && wanted.isNotEmpty()) return
                for ((id, access) in wanted) {
                    running.getOrPut(id) {
                        val pairing = AlertPairing(access, snapshots) { settings.value.wantsViewerAlerts }
                        Running(access, remote, scope.launch { watch(pairing, remote) })
                    }
                }
                count(wanted.size)
                if (wanted.isEmpty()) stop(startId)
                return
            }
            removed = true
            stale.values.forEach { it.job.cancel() }
            for ((id, active) in stale) {
                active.job.join()
                running.remove(id)
                remove(id)
            }
            // Re-read both flows after joining. An off/on during shutdown may have no next emission.
        }
    }
}

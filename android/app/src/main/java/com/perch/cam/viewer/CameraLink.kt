package com.perch.cam.viewer

import android.content.Context
import com.perch.cam.away.AwayRoute
import com.perch.cam.away.ViewerTunnels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull

sealed interface LinkState {
    object Connecting : LinkState
    data class Online(val status: CameraStatus) : LinkState
    /** Nothing answered; Perch keeps trying. */
    object Unreachable : LinkState
    /** The camera has a new access code. */
    object SignedOut : LinkState
}

/** One paired camera and its current state. It only talks to the camera while a screen shows it. */
class CameraLink(
    val id: String,
    scope: CoroutineScope,
    away: AwayRoute? = null,
    private val camera: () -> PairedCamera,
    private val onStatus: (CameraStatus) -> Unit = {}
) {
    val client = CameraClient(away = away, camera = camera)
    val name: String get() = camera().name

    val state: StateFlow<LinkState> = flow {
        var failures = 0
        while (true) {
            val next = try {
                val status = client.status()
                failures = 0
                onStatus(status)
                LinkState.Online(status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CameraHttpException) {
                failures++
                if (e.status == 401) LinkState.SignedOut else LinkState.Unreachable
            } catch (e: Exception) {
                failures++
                LinkState.Unreachable
            }
            // One lost request on Wi-Fi is normal and must not blank the picture.
            if (failures != 1 || next == LinkState.SignedOut) emit(next)
            // The camera blocks an address for a minute after 5 wrong codes, so ask rarely then.
            withTimeoutOrNull(if (next == LinkState.SignedOut) 30_000L else minOf(2_000L + failures * 1_000L, 10_000L)) {
                (away?.cameraBack ?: emptyFlow()).firstOrNull { it == id } ?: awaitCancellation()
            }
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(3_000), LinkState.Connecting)
}

/** One [CameraLink] per paired camera, shared by all screens. */
class CameraLinks internal constructor(
    private val paired: StateFlow<List<PairedCamera>>,
    private val away: AwayRoute?,
    private val refresh: (id: String, expectedToken: String, name: String, hosts: List<String>, service: String?) -> Unit
) {
    // Keep the original pairing in memory. The client's token follows the store and can already be new.
    private class Entry(val token: String, val scope: CoroutineScope, val link: CameraLink)
    private val links = HashMap<String, Entry>()

    @Synchronized
    fun forCameras(cameras: List<PairedCamera>): List<CameraLink> {
        val byId = cameras.associateBy { it.id }
        val iterator = links.iterator()
        while (iterator.hasNext()) {
            val (id, entry) = iterator.next()
            if (byId[id]?.token != entry.token) {
                entry.scope.cancel()
                iterator.remove()
            }
        }
        return cameras.map { camera ->
            links.getOrPut(camera.id) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                Entry(camera.token, scope, create(camera, scope))
            }.link
        }
    }

    private fun create(first: PairedCamera, scope: CoroutineScope) = CameraLink(
        id = first.id,
        scope = scope,
        away = away,
        camera = { paired.value.firstOrNull { it.id == first.id } ?: first },
        onStatus = { s ->
            if (s.hosts.isNotEmpty() || s.service != null) {
                refresh(s.cameraId, first.token, s.name.ifBlank { first.name }, s.hosts, s.service)
            }
        }
    )

    companion object {
        @Volatile
        private var instance: CameraLinks? = null

        fun get(context: Context): CameraLinks = instance ?: synchronized(this) {
            val store = CameraStore.get(context)
            instance ?: CameraLinks(store.cameras, ViewerTunnels.get(context), store::refresh).also { instance = it }
        }

        /** The camera phone looking at its own clips, through the same API as every other viewer. */
        fun toThisPhone(id: String, name: String, port: Int, token: String, scope: CoroutineScope): CameraLink {
            val self = PairedCamera(id, name, port, token, listOf("127.0.0.1"))
            return CameraLink(id, scope, camera = { self })
        }
    }
}

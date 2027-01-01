package com.perch.cam.viewer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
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
import okhttp3.Dns

// The callback counts even short A -> B -> A transitions. Check activeNetwork as well:
// Android can switch the default before delivering the callback to ViewerTunnels.
internal fun viewerNetwork(context: Context, networks: AlertNetwork<Network>): () -> LanNetwork? {
    val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return { null }
    return {
        val generation = networks.generation
        connectivity.activeNetwork?.let { network ->
            val dns = object : Dns {
                override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
            }
            LanNetwork(network.socketFactory, dns) {
                connectivity.activeNetwork == network && networks.generation == generation
            }
        }
    }
}

sealed interface LinkState {
    object Connecting : LinkState
    data class Online(val status: CameraStatus, val ownerRevision: Long = 0, val remote: Boolean = false) : LinkState
    /** Nothing answered; Perch keeps trying. */
    object Unreachable : LinkState
    /** The camera refused this code. */
    object SignedOut : LinkState
}

/** One paired camera and its current state. It only talks to the camera while a screen shows it. */
class CameraLink internal constructor(
    val id: String,
    scope: CoroutineScope,
    away: AwayRoute? = null,
    lanNetwork: () -> LanNetwork? = { null },
    internal val access: AlertAccess? = null, // Only the phone viewing itself has no store entry.
    private val camera: () -> PairedCamera?,
    private val onStatus: (CameraStatus) -> Unit = {}
) {
    val client = CameraClient(away = away, lanNetwork = lanNetwork, ownPhone = access == null, camera = camera)
    val name: String get() = camera()?.name ?: "Camera"
    internal val current: PairedCamera? get() = camera()

    val state: StateFlow<LinkState> = flow {
        var failures = 0
        while (true) {
            val next = try {
                val online = client.linkStatus()
                failures = 0
                onStatus(online.status)
                online
            } catch (e: CancellationException) {
                throw e
            } catch (e: CameraHttpException) {
                failures++
                if (e.deniesAccess) LinkState.SignedOut else LinkState.Unreachable
            } catch (e: Exception) {
                failures++
                LinkState.Unreachable
            }
            // A successful refresh can itself change the service and retire this link.
            if (camera() == null) return@flow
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
    private val snapshots: StateFlow<CameraSnapshot>,
    private val away: AwayRoute?,
    private val lanNetwork: () -> LanNetwork? = { null },
    private val refresh: (AlertAccess, CameraStatus) -> Unit
) {
    private class Entry(val scope: CoroutineScope, val link: CameraLink)
    private val links = HashMap<AlertAccess, Entry>()

    @Synchronized
    fun forCameras(): List<CameraLink> {
        // A slow screen must never reinstall an older snapshot over a newer one.
        val snapshot = snapshots.value
        val iterator = links.iterator()
        while (iterator.hasNext()) {
            val (access, entry) = iterator.next()
            if (snapshot.resolve(access) == null) {
                entry.scope.cancel()
                iterator.remove()
            }
        }
        return snapshot.access.values.map { access ->
            links.getOrPut(access) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val link = CameraLink(
                    id = access.id,
                    scope = scope,
                    away = away,
                    lanNetwork = lanNetwork,
                    access = access,
                    camera = { snapshots.value.resolve(access) },
                    onStatus = { refresh(access, it) }
                )
                Entry(scope, link)
            }.link
        }
    }

    companion object {
        @Volatile
        private var instance: CameraLinks? = null

        fun get(context: Context): CameraLinks = instance ?: synchronized(this) {
            val store = CameraStore.get(context)
            val tunnels = ViewerTunnels.get(context)
            instance ?: CameraLinks(store.snapshots, tunnels, viewerNetwork(context, tunnels.networks), store::refresh)
                .also { instance = it }
        }

        /** The camera phone looking at its own clips, through the same API as every other viewer. */
        fun toThisPhone(id: String, name: String, port: Int, token: String, scope: CoroutineScope): CameraLink {
            val self = PairedCamera(id, name, port, token, listOf("127.0.0.1"))
            return CameraLink(id, scope, camera = { self })
        }
    }
}

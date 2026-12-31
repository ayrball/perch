package com.perch.cam.viewer

import android.app.NotificationManager
import android.content.Context
import com.perch.cam.data.KeystoreSecretCipher
import com.perch.cam.data.SecretCipher
import com.perch.cam.util.MiniJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Check the pairing against the list under the edit lock, even if the response arrived earlier. */
internal fun refreshPairing(
    id: String, expectedToken: String, name: String, hosts: List<String>, service: String?
): (List<PairedCamera>) -> List<PairedCamera> = { cameras ->
    cameras.map { camera ->
        if (camera.id == id && camera.token == expectedToken) {
            camera.copy(name = name, hosts = hosts.ifEmpty { camera.hosts }, service = service)
        } else camera
    }
}

internal class AlertCameraIds(val ids: List<String>, val complete: Boolean = true)

// An ID can still identify an old notification even when its pairing cannot grant access.
internal class CameraSnapshot(
    val cameras: List<PairedCamera>,
    val alerts: AlertCameraIds,
    previous: CameraSnapshot? = null
) {
    // Compare consecutive publications, never just the two values a slow collector observes.
    // Keep only the identity, not a chain of old snapshots or credentials.
    private val byId = cameras.distinctBy { it.id }.associateBy { it.id }
    val access: Map<String, AlertAccess> = byId.mapValues { (id, camera) ->
        val retained = previous?.let { prior ->
            val old = prior.byId[id]
            if (old != null && old.token == camera.token && old.service == camera.service) prior.access[id] else null
        }
        retained ?: AlertAccess(id)
    }

    fun resolve(expected: AlertAccess): PairedCamera? =
        if (access[expected.id] === expected) byId[expected.id] else null

    fun edit(change: (List<PairedCamera>) -> List<PairedCamera>, persist: (String) -> Unit): CameraSnapshot? {
        // Never rewrite a partial list, even for an automatic address refresh.
        if (!alerts.complete) return null
        val next = change(cameras)
        if (next == cameras) return this
        // PairingCode cannot read back a camera without any route. Keep the last valid list.
        if (next.any { it.hosts.isEmpty() && it.service == null }) return null
        persist(MiniJson.stringify(mapOf("cameras" to next.map { it.toMap() })))
        return CameraSnapshot(next, AlertCameraIds(next.map { it.id }), this)
    }
}

// A failed preference read is not a first install. Keep edits blocked until the viewer retries.
internal fun initialCameraSnapshot(read: () -> String?, decrypt: (String) -> String): CameraSnapshot =
    try {
        readCameraSnapshot(read(), decrypt)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        CameraSnapshot(emptyList(), AlertCameraIds(emptyList(), false))
    }

internal fun readCameraSnapshot(stored: String?, decrypt: (String) -> String): CameraSnapshot {
    if (stored == null) return CameraSnapshot(emptyList(), AlertCameraIds(emptyList()))
    val json = decrypt(stored)
    // Preserve the legacy pairing parser even for ambiguous data.
    val strict = MiniJson.parseObjectStrict(json)
    val rows = (strict ?: MiniJson.parseObject(json))?.get("cameras") as? List<*>
        ?: return CameraSnapshot(emptyList(), AlertCameraIds(emptyList(), false))
    val ids = mutableListOf<String>()
    @Suppress("UNCHECKED_CAST")
    val cameras = rows.mapNotNull { row ->
        val fields = row as? Map<String, Any?> ?: return@mapNotNull null
        PairingCode.cameraId(fields["id"])?.let { ids.add(it) }
        PairingCode.fromMap(fields)
    }
    val complete = cameras.size == rows.size && strict != null
    return CameraSnapshot(cameras, AlertCameraIds(ids, complete))
}

/** Reads can overlap. Serialize publication with final alert checks. Never hold a list lock during cleanup. */
internal class CameraListState(initial: CameraSnapshot) {
    private val current = MutableStateFlow(initial)
    val snapshots = current.asStateFlow()
    private val paired = MutableStateFlow(initial.cameras)
    val cameras = paired.asStateFlow()

    private fun publish(next: CameraSnapshot) {
        current.value = next
        paired.value = next.cameras
    }

    fun edit(change: (List<PairedCamera>) -> List<PairedCamera>, persist: (String) -> Unit): Boolean =
        synchronized(ViewerAlertPrivacy) {
            val updated = current.value.edit(change, persist) ?: return false
            publish(updated)
            true
        }

    // A delayed status can outlive a removal or two code changes. Check identity inside the edit lock.
    fun refresh(expected: AlertAccess, status: CameraStatus, persist: (String) -> Unit) {
        synchronized(ViewerAlertPrivacy) {
            val camera = current.value.resolve(expected) ?: return
            if (status.cameraId != camera.id) return
            // Empty reported hosts keep saved addresses. A service-only pairing needs a new address first.
            if (status.service == null && status.hosts.isEmpty() && camera.hosts.isEmpty()) return
            edit(refreshPairing(camera.id, camera.token, status.name.ifBlank { camera.name }, status.hosts, status.service), persist)
        }
    }

    fun add(camera: PairedCamera, cancel: (String, Int) -> Unit, persist: (String) -> Unit): CameraStore.Addition =
        synchronized(ViewerAlertPrivacy) {
            val before = current.value
            if (!before.alerts.complete || (camera.hosts.isEmpty() && camera.service == null)) return CameraStore.Addition.BLOCKED
            val replacing = before.cameras.any { it.id == camera.id && it.token != camera.token }
            if (replacing && !ViewerAlertPrivacy.clearCamera(camera.id, cancel)) {
                return CameraStore.Addition.ALERTS_PENDING
            }
            edit({ list ->
                if (list.none { it.id == camera.id }) list + camera
                else list.map { if (it.id == camera.id) camera else it }
            }, persist)
            CameraStore.Addition.ADDED
        }

    suspend fun retry(read: suspend () -> String?, decrypt: (String) -> String) {
        val before = current.value
        if (before.alerts.complete) return
        val recovered = withContext(Dispatchers.IO) {
            try {
                // A missing key is normal at first install, never proof of recovery.
                val stored = read() ?: return@withContext null
                readCameraSnapshot(stored, decrypt).takeIf {
                    // Never drop a known notification tag during recovery.
                    it.alerts.complete && it.alerts.ids.toSet().containsAll(before.alerts.ids)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        } ?: return
        val context = currentCoroutineContext()
        synchronized(ViewerAlertPrivacy) {
            context.ensureActive()
            // Another viewer may already have recovered the list and edited it.
            if (current.value === before) publish(CameraSnapshot(recovered.cameras, recovered.alerts, before))
        }
    }
}

/** The paired cameras. Stored encrypted, because each entry holds an access token. */
class CameraStore private constructor(context: Context, private val cipher: SecretCipher) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("perch_cameras", Context.MODE_PRIVATE)
    private fun stored() = prefs.getString(KEY, null)
    private val state = CameraListState(initialCameraSnapshot({ stored() }, cipher::decrypt))
    internal val snapshots = state.snapshots
    internal val alertIds: AlertCameraIds get() = snapshots.value.alerts
    val cameras: StateFlow<List<PairedCamera>> = state.cameras

    internal suspend fun retryIfIncomplete() = state.retry({ stored() }, cipher::decrypt)

    enum class Addition { BLOCKED, ADDED, ALERTS_PENDING }

    fun add(camera: PairedCamera): Addition = state.add(camera, { tag, number ->
        app.getSystemService(NotificationManager::class.java).cancel(tag, number)
    }, ::persist)

    enum class Removal { BLOCKED, REMOVED, ALERTS_PENDING }

    internal fun remove(expected: AlertAccess?): Removal = synchronized(ViewerAlertPrivacy) {
        // A confirmation from the previous screen must not remove the replacement or clear its alerts.
        val snapshot = snapshots.value
        if (!snapshot.alerts.complete || expected == null || snapshot.resolve(expected) == null) return Removal.BLOCKED
        ViewerAlertPrivacy.removeCamera(app, expected.id) {
            edit { list -> list.filterNot { it.id == expected.id } }
        }
    }

    /** Keeps up with a camera whose address or name changed. */
    internal fun refresh(expected: AlertAccess, status: CameraStatus) = state.refresh(expected, status, ::persist)

    private fun edit(change: (List<PairedCamera>) -> List<PairedCamera>): Boolean =
        state.edit(change, ::persist)

    private fun persist(json: String) {
        prefs.edit().putString(KEY, cipher.encrypt(json)).apply()
    }

    companion object {
        private const val KEY = "cameras"

        @Volatile
        private var instance: CameraStore? = null

        fun get(context: Context): CameraStore = instance ?: synchronized(this) {
            instance ?: CameraStore(context, KeystoreSecretCipher()).also { instance = it }
        }
    }
}

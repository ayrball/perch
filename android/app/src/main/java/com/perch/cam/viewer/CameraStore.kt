package com.perch.cam.viewer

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
internal class CameraSnapshot(val cameras: List<PairedCamera>, val alerts: AlertCameraIds) {
    fun edit(change: (List<PairedCamera>) -> List<PairedCamera>, persist: (String) -> Unit): CameraSnapshot? {
        // Never rewrite a partial list, even for an automatic address refresh.
        if (!alerts.complete) return null
        val next = change(cameras)
        if (next == cameras) return this
        persist(MiniJson.stringify(mapOf("cameras" to next.map { it.toMap() })))
        return CameraSnapshot(next, AlertCameraIds(next.map { it.id }))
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

/** Reads can overlap. Only edits and publication share a monitor, never alert cleanup. */
internal class CameraListState(initial: CameraSnapshot) {
    private val current = MutableStateFlow(initial)
    val snapshots = current.asStateFlow()
    private val paired = MutableStateFlow(initial.cameras)
    val cameras = paired.asStateFlow()

    private fun publish(next: CameraSnapshot) {
        current.value = next
        paired.value = next.cameras
    }

    @Synchronized
    fun edit(change: (List<PairedCamera>) -> List<PairedCamera>, persist: (String) -> Unit): Boolean {
        val updated = current.value.edit(change, persist) ?: return false
        publish(updated)
        return true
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
        synchronized(this) {
            context.ensureActive()
            // Another viewer may already have recovered the list and edited it.
            if (current.value === before) publish(recovered)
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

    /** Pairing a camera again replaces its old entry, in the same place. */
    fun add(camera: PairedCamera) = edit { list ->
        if (list.any { it.id == camera.id }) list.map { if (it.id == camera.id) camera else it } else list + camera
    }

    enum class Removal { BLOCKED, REMOVED, ALERTS_PENDING }

    fun remove(id: String): Removal {
        if (!alertIds.complete) return Removal.BLOCKED
        // Enter privacy first. No store edit acquires the privacy monitor.
        return ViewerAlertPrivacy.removeCamera(app, id) {
            edit { list -> list.filterNot { it.id == id } }
        }
    }

    /** Keeps up with a camera whose address or name changed. */
    fun refresh(id: String, expectedToken: String, name: String, hosts: List<String>, service: String?) {
        edit(refreshPairing(id, expectedToken, name, hosts, service))
    }

    private fun edit(change: (List<PairedCamera>) -> List<PairedCamera>): Boolean =
        state.edit(change) { json ->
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

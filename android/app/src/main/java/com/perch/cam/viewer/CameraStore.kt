package com.perch.cam.viewer

import android.content.Context
import com.perch.cam.data.KeystoreSecretCipher
import com.perch.cam.data.SecretCipher
import com.perch.cam.util.MiniJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

/** The paired cameras. Stored encrypted, because each entry holds an access token. */
class CameraStore private constructor(context: Context, private val cipher: SecretCipher) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("perch_cameras", Context.MODE_PRIVATE)
    private val _cameras = MutableStateFlow(load())
    val cameras: StateFlow<List<PairedCamera>> = _cameras.asStateFlow()

    private fun load(): List<PairedCamera> {
        val json = cipher.decrypt(prefs.getString(KEY, "").orEmpty())
        val list = MiniJson.parseObject(json)?.get("cameras") as? List<*> ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return list.mapNotNull { (it as? Map<String, Any?>)?.let(PairingCode::fromMap) }
    }

    /** Pairing a camera again replaces its old entry, in the same place. */
    fun add(camera: PairedCamera) = edit { list ->
        if (list.any { it.id == camera.id }) list.map { if (it.id == camera.id) camera else it } else list + camera
    }

    fun remove(id: String) {
        edit { list -> list.filterNot { it.id == id } }
        ViewerAlertPrivacy.removed(app, id)
    }

    /** Keeps up with a camera whose address or name changed. */
    fun refresh(id: String, expectedToken: String, name: String, hosts: List<String>, service: String?) =
        edit(refreshPairing(id, expectedToken, name, hosts, service))

    @Synchronized
    private fun edit(change: (List<PairedCamera>) -> List<PairedCamera>) {
        val next = change(_cameras.value)
        if (next == _cameras.value) return
        val json = MiniJson.stringify(mapOf("cameras" to next.map { it.toMap() }))
        prefs.edit().putString(KEY, cipher.encrypt(json)).apply()
        _cameras.value = next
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

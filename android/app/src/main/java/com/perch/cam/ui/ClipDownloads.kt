package com.perch.cam.ui

import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PhoneRole
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.CameraStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

private const val PICKER_STATE = "perch.clip.download"

/** A key belongs to one launch, even if Android replaces the activity before delivery. */
internal class PendingClipDownload<R : Any, T : Any> {
    private class Entry<R, T>(val key: String, val request: R, var target: T? = null)

    private var entry by mutableStateOf<Entry<R, T>?>(null)
    val busy get() = entry != null
    val waitingKey get() = entry?.takeIf { it.target == null }?.key

    fun begin(request: R): String? {
        if (busy) return null
        val key = "$PICKER_STATE.${UUID.randomUUID()}"
        entry = Entry(key, request)
        return key
    }

    fun receive(key: String, target: T?): Boolean {
        val pending = entry ?: return false
        if (pending.key != key || pending.target != null) return false
        if (target == null) entry = null else pending.target = target
        return target != null
    }

    fun take(resumed: Boolean, locked: Boolean): Pair<R, T>? {
        val pending = entry ?: return null
        val target = pending.target ?: return null
        if (!resumed || locked) return null
        entry = null
        return pending.request to target
    }
}

internal class ClipDownloadRequest(val link: CameraLink, val clipId: Long, val role: PhoneRole) {
    // The same ID can be paired again. Compare credentials in memory only.
    val token = link.client.token
}

// Never retain an activity, launcher, or unlock decision across rotation.
internal class ClipDownloadModel : ViewModel() {
    val pending = PendingClipDownload<ClipDownloadRequest, Uri>()
}

internal class ClipDownloads(
    private val activity: ComponentActivity,
    private val viewer: ViewerSession
) : DefaultLifecycleObserver {
    private val settings = PerchPreferences(activity).settingsFlow
    private val pending = ViewModelProvider(activity)[ClipDownloadModel::class.java].pending
    private var transfer: Job? = null
    private var transferring by mutableStateOf(false)
    val busy get() = pending.busy || transferring
    private var picker: ActivityResultLauncher<String>? = null
    private val contract = ActivityResultContracts.CreateDocument("video/mp4")

    init {
        // Save only the routing key. After process death there is no owner for that result.
        val state = activity.savedStateRegistry
        val restored = state.consumeRestoredStateForKey(PICKER_STATE)?.getString("key")
        state.registerSavedStateProvider(PICKER_STATE) {
            Bundle().apply { putString("key", pending.waitingKey) }
        }
        if (restored != null && restored != pending.waitingKey) {
            activity.activityResultRegistry.register(restored, activity, contract) { /* Discard without file access. */ }
        }
        pending.waitingKey?.let { picker = registerPicker(it) }
        activity.lifecycle.addObserver(this)
    }

    private fun registerPicker(key: String) =
        activity.activityResultRegistry.register(key, contract) { target ->
            if (pending.receive(key, target)) startIfReady()
        }

    private val resumed get() = activity.lifecycle.currentState == Lifecycle.State.RESUMED
    private fun locked(role: PhoneRole) = role == PhoneRole.UNSET ||
        (role == PhoneRole.VIEWER && viewer.lockEnabled && !viewer.unlocked)

    private fun current(request: ClipDownloadRequest): Boolean {
        val now = settings.value
        if (now.role != request.role) return false
        return when (now.role) {
            PhoneRole.CAMERA -> now.cameraId == request.link.id && now.controlToken == request.token
            PhoneRole.VIEWER -> CameraStore.get(activity).cameras.value.any {
                it.id == request.link.id && it.token == request.token
            }
            PhoneRole.UNSET -> false
        }
    }

    fun choose(link: CameraLink, clipId: Long, filename: String) {
        val role = settings.value.role
        if (busy || !resumed || locked(role)) return
        val request = ClipDownloadRequest(link, clipId, role)
        if (!current(request)) return
        val key = pending.begin(request) ?: return
        try {
            picker?.unregister()
            val launcher = registerPicker(key)
            picker = launcher
            launcher.launch(filename)
        } catch (_: RuntimeException) {
            pending.receive(key, null)
            report(false)
        }
    }

    override fun onResume(owner: LifecycleOwner) = startIfReady()

    fun startIfReady() {
        val role = settings.value.role
        val (request, target) = pending.take(resumed, locked(role)) ?: return
        if (request.role != role) return
        if (!current(request)) {
            report(false)
            return
        }
        transferring = true
        transfer = activity.lifecycleScope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    val resolver = activity.contentResolver
                    var opened = false
                    try {
                        // The camera address may have changed while the picker was open.
                        if (request.link.client.status().cameraId != request.link.id || !current(request)) {
                            throw IOException("Camera changed")
                        }
                        ensureActive()
                        (resolver.openOutputStream(target) ?: throw IOException()).use {
                            opened = true
                            request.link.client.downloadClip(request.clipId, it)
                            ensureActive()
                            if (!current(request)) throw IOException("Camera changed")
                        }
                        true
                    } catch (e: Exception) {
                        // A partial clip must not look like a successful download.
                        if (opened) runCatching { DocumentsContract.deleteDocument(resolver, target) }
                        if (e is CancellationException) throw e
                        false
                    }
                }
                if (resumed && !locked(request.role) && current(request)) report(ok)
            } finally {
                transferring = false
            }
        }
    }

    private fun report(ok: Boolean) {
        Toast.makeText(activity, if (ok) "Clip downloaded" else "The download failed. Try again.", Toast.LENGTH_LONG).show()
    }

    fun onLock() {
        if (viewer.lockEnabled && settings.value.role == PhoneRole.VIEWER) transfer?.cancel()
    }

    fun dispose() {
        transfer?.cancel()
        activity.lifecycle.removeObserver(this)
        picker?.unregister()
    }
}

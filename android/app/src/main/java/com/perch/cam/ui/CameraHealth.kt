package com.perch.cam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.perch.cam.util.formatBytes
import com.perch.cam.viewer.CameraStatus
import com.perch.cam.viewer.CameraClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

internal fun CameraStatus.restartNote(): String? {
    if (access != "owner" || autoRestarts <= 0) return null
    val reason = when (lastAutoRestart) {
        "camera_closed" -> "the camera closed"
        "frames_stalled" -> "video frames stopped arriving"
        "recording_stalled" -> "recording stopped progressing"
        else -> "unknown"
    }
    val attempts = if (autoRestarts == 1) "attempt" else "attempts"
    return "$autoRestarts automatic restart $attempts since the service started. Last trigger: $reason."
}

internal fun recordingLabel(s: CameraStatus): String = when {
    s.paused -> "Paused"
    s.cameraUnavailable -> "Camera unavailable"
    s.recordingGap -> "Not recording"
    !s.recording -> "Waiting for video"
    else -> s.quality
}

@Composable
internal fun CameraHealth(s: CameraStatus, remote: Boolean) {
    GroupTitle("Camera health")
    ValueRow("Connection", if (remote) "Remote" else "Local network")
    ValueRow("Recording", recordingLabel(s), danger = s.recordingGap)
    s.restartNote()?.let { Note(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
    s.lastClip?.takeIf { it > 0 }?.let {
        ValueRow("Last clip", DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)))
    }
    ValueRow("Battery", "${s.batteryPercent}% · ${if (s.charging) "Charging" else "On battery"}")
    ValueRow("Temperature", "${s.batteryTemperature.roundToInt()} °C")
    if (s.throttled) Note("The phone has reduced performance. Move it out of sunlight and check ventilation.", Modifier.padding(16.dp), danger = true)
    ValueRow("Clip storage", "${formatBytes(s.storageUsed)} of ${formatBytes(s.storageLimit)}")
    s.freeBytes?.let { ValueRow("Free on phone", formatBytes(it)) }
    ValueRow("Google Drive", when (s.backupState) {
        "connected" -> if (s.backupQueue == 0) "Queue empty" else "${s.backupQueue} waiting"
        "needs_auth" -> "Sign in again"
        "full" -> "Drive is full"
        "failed" -> "Check backup on camera"
        "off" -> "Uploads off"
        "disconnected" -> "Disconnected"
        else -> "Unknown"
    })
}

@Composable
internal fun BlackScreen(exit: () -> Unit) {
    Dialog(onDismissRequest = exit, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        DisposableEffect(view) {
            val window = (view.parent as? DialogWindowProvider)?.window
            window?.let {
                it.attributes = it.attributes.apply { screenBrightness = 0f }
                WindowCompat.getInsetsController(it, view).hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose { }
        }
        Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {
            detectTapGestures(onDoubleTap = { exit() })
        })
    }
}

@Composable
internal fun FamilyManagement(session: RemoteSettingsSession, online: Boolean) {
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<CameraClient.Family?>(null) }
    var confirm by remember(online) { mutableStateOf<CameraClient.Grant?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun refresh(remove: String? = null) {
        if (busy || !session.online()) return
        confirm = null
        info = null
        busy = true
        scope.launch {
            try {
                info = session.family(remove)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { info = null }
            finally { busy = false }
        }
    }
    ValueRow("Family and access history", if (open) "Hide" else "Show", enabled = online || open) {
        open = !open
        confirm = null
        if (open) refresh()
    }
    if (!open) return
    if (busy) Note("Checking access…", Modifier.padding(16.dp))
    if (!busy && info == null) {
        Note("Could not confirm access.", Modifier.padding(horizontal = 16.dp))
        QuietButton("Retry list", Modifier.padding(16.dp), enabled = online) { refresh() }
    }
    info?.let { data ->
        if (data.codes.isEmpty()) Note("Create family codes on the camera phone.", Modifier.padding(16.dp))
        data.codes.forEach { code ->
            ValueRow(code.name, if (code.clips) "Clips · Revoke" else "Live · Revoke", enabled = online && !busy) { confirm = code }
        }
        Note("Recent sessions by pairing code", Modifier.padding(16.dp))
        data.history.forEach { Note(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
    }
    confirm?.let { code ->
        val confirmation = rememberCoroutineScope()
        Confirm("Remove ${code.name}?", "This code stops working. Only viewers using this code disconnect.", "Revoke", { confirm = null }) {
            if (confirmation.isActive && open && info?.codes?.any { it === code } == true) refresh(code.id)
        }
    }
}

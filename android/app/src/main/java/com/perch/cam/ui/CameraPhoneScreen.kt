package com.perch.cam.ui

import android.content.res.Configuration
import android.view.ViewGroup
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryFull
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.perch.cam.PerchApp
import com.perch.cam.backup.BackupStatusStore
import com.perch.cam.camera.CameraEngine
import com.perch.cam.camera.CameraEngineState
import com.perch.cam.camera.ClipPolicy
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.RecordMode
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import com.perch.cam.service.RecordingService
import com.perch.cam.util.BatteryStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

/** What the camera phone shows. [service] is null while recording is stopped or still starting. */
@Composable
fun CameraPhoneScreen(
    prefs: PerchPreferences,
    service: RecordingService?,
    stopped: Boolean,
    hasCamera: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onAllowCamera: () -> Unit,
    onAddViewer: () -> Unit,
    onClips: () -> Unit,
    onSettings: () -> Unit
) = Screen {
    val context = LocalContext.current
    val s by prefs.settingsFlow.collectAsState()
    val idle = remember { MutableStateFlow(CameraEngineState()) }
    val engine by (service?.cameraEngine?.engineState ?: idle).collectAsState()
    val noBattery = remember { MutableStateFlow(BatteryStatus()) }
    val battery by (service?.battery ?: noBattery).collectAsState()
    val noViewers = remember { MutableStateFlow(0) }
    val viewers by (service?.viewerCount ?: noViewers).collectAsState()
    val backup by remember { BackupStatusStore.get(context).status }.collectAsState()
    val clips by remember { PerchApp.instance.database.recordingDao().getAllRecordings().map { ClipSummary.of(it) } }
        .collectAsState(ClipSummary())
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    WhileVisible { while (true) { now = System.currentTimeMillis(); delay(15_000) } }
    var dark by remember { mutableStateOf(false) }
    var askStop by remember { mutableStateOf(false) }

    TopBar(s.cameraName.ifBlank { "Camera" }, null) {
        IconButton(onSettings) { Icon(Icons.Outlined.Settings, "Settings") }
    }
    val picture: @Composable (Modifier) -> Unit = { m ->
        Box(m.clip(RoundedCornerShape(24.dp)).background(Color(0xFF111111)), contentAlignment = Alignment.Center) {
            if (service != null) Preview(service.cameraEngine) else Text(if (stopped || !hasCamera) "Camera off" else "Starting", color = Color(0xFFB5B5B5))
        }
    }
    val rows: @Composable () -> Unit = {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text(
                when {
                    !hasCamera -> "Perch can't use the camera"
                    stopped -> "Not recording"
                    !engine.isRecording -> if (s.continuousRecording) "Starting" else "Recording is paused"
                    ClipPolicy.effectiveMode(s) == RecordMode.CONTINUOUS -> "Recording everything"
                    engine.isSavingClip -> "Recording a clip now"
                    else -> "Recording motion"
                },
                fontSize = 24.sp, fontWeight = FontWeight.SemiBold
            )
            Text(
                (if (engine.isRecordingAudio) "With sound. " else "") +
                    (clips.lastEnded?.let { "Last clip ${ago(it, now, context)}" } ?: "No clips yet"),
                Modifier.padding(top = 2.dp), color = palette.muted, fontSize = 16.sp
            )
        }
        Line()
        if (service != null && hasCamera) {
            ValueRow("Black screen", "Double tap to return") { dark = true }
            Line()
        }
        ValueRow("Clips", "See the day", icon = Icons.Outlined.VideoLibrary, onClick = onClips)
        Line()
        ValueRow(
            "Google Drive",
            when {
                !s.googleDriveConnected -> "Not connected"
                backup.needsAuth -> "Sign in again"
                backup.driveFull -> "Drive is full"
                !s.autoUpload -> "Off"
                backup.lastError != null -> "Check backup"
                else -> clips.backupLabel
            },
            icon = Icons.Outlined.Cloud, onClick = onSettings
        )
        Line()
        if (service != null) ValueRow(
            "Battery",
            "${battery.levelPercentage}%${if (battery.isPluggedIn) "" else ", not charging"}, " +
                (if (battery.isOverheating) "too hot, " else "") + "${battery.temperatureCelsius.roundToInt()} °C",
            icon = Icons.Outlined.BatteryFull
        )
        if (service != null) Line()
        ValueRow("Add a viewer", if (viewers == 0) "Show code" else "$viewers watching", icon = Icons.Outlined.QrCode2, onClick = onAddViewer)
        Line()
    }
    val button: @Composable () -> Unit = {
        Box(Modifier.fillMaxWidth().padding(16.dp)) {
            when {
                !hasCamera -> MainButton("Allow camera", Modifier.fillMaxWidth(), onClick = onAllowCamera)
                stopped -> MainButton("Start recording", Modifier.fillMaxWidth(), onClick = onStart)
                !s.continuousRecording -> MainButton("Resume recording", Modifier.fillMaxWidth()) { prefs.updateSettings { it.copy(continuousRecording = true) } }
                else -> QuietButton("Stop recording", Modifier.fillMaxWidth()) { askStop = true }
            }
        }
    }
    if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE) {
        Row(Modifier.weight(1f)) {
            picture(Modifier.weight(1f).fillMaxHeight().padding(start = 16.dp, bottom = 16.dp))
            Column(Modifier.weight(1f)) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { rows() }
                button()
            }
        }
    } else {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            picture(Modifier.fillMaxWidth().padding(horizontal = 16.dp).aspectRatio(4f / 3f))
            rows()
        }
        button()
    }
    if (dark && service != null && hasCamera) BlackScreen { dark = false }
    if (askStop) Confirm(
        "Stop recording?", "Nothing is recorded and nobody can watch until you start it again.", "Stop", { askStop = false }, onStop
    )
}

internal data class ClipSummary(
    val lastEnded: Long? = null,
    val waiting: Int = 0,
    val localOnly: Int = 0
) {
    val backupLabel: String
        get() = when {
            waiting > 0 -> "$waiting to save"
            localOnly > 0 -> "$localOnly local only"
            else -> "All saved"
        }

    companion object {
        fun of(items: List<RecordingItem>) = ClipSummary(
            lastEnded = items.maxOfOrNull { it.endedAt },
            waiting = items.count {
                it.localAvailable && it.uploadStatus != UploadStatus.UPLOADED && it.uploadStatus != UploadStatus.PRIVATE_LOCAL
            },
            localOnly = items.count { it.localAvailable && it.uploadStatus == UploadStatus.PRIVATE_LOCAL }
        )
    }
}

@Composable
private fun Preview(engine: CameraEngine) {
    val context = LocalContext.current
    val view = remember {
        PreviewView(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    DisposableEffect(engine, view) {
        engine.attachSurfaceProvider(view.surfaceProvider)
        onDispose { engine.attachSurfaceProvider(null) }
    }
    AndroidView({ view }, Modifier.fillMaxSize().clipToBounds())
}

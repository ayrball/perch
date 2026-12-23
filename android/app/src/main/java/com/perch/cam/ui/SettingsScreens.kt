package com.perch.cam.ui

import android.Manifest
import android.accounts.AccountManager
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.perch.cam.PerchApp
import com.perch.cam.backup.BackupStatusStore
import com.perch.cam.backup.ConnectOutcome
import com.perch.cam.backup.DriveApiHelper
import com.perch.cam.backup.DriveConnector
import com.perch.cam.control.RemoteSettings
import com.perch.cam.control.RemoteSettingsChange
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.VideoQuality
import com.perch.cam.streaming.StreamState
import com.perch.cam.util.PermissionHelper
import com.perch.cam.util.formatBytes
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.LinkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Settings on a viewer phone: the cameras. */
@Composable
fun ViewerSettingsScreen(
    links: List<CameraLink>, onCamera: (CameraLink) -> Unit, onAdd: () -> Unit, onBecomeCamera: () -> Unit, onBack: () -> Unit
) = Screen {
    var askCamera by remember { mutableStateOf(false) }
    TopBar("Settings", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        GroupTitle("Cameras")
        links.forEach { link ->
            val state by link.state.whileVisible()
            val status = (state as? LinkState.Online)?.status
            ValueRow(
                link.name,
                when (state) {
                    is LinkState.Online -> "${status!!.batteryPercent}%, ${status.batteryTemperature.roundToInt()} °C"
                    LinkState.Connecting -> "Connecting"
                    LinkState.Unreachable -> "Can't reach it"
                    LinkState.SignedOut -> "Has a new code"
                }
            ) { onCamera(link) }
            Line()
        }
        QuietButton("Add a camera", Modifier.padding(16.dp), onClick = onAdd)
        GroupTitle("This phone")
        ValueRow("Use it as", "Viewer") { askCamera = true }
        Spacer(Modifier.height(24.dp))
    }
    if (askCamera) Confirm(
        "Make this phone a camera?", "It starts to record. The cameras you added stay saved.", "Make it a camera", { askCamera = false }, onBecomeCamera
    )
}

/** One camera's settings, changed from a viewer phone. */
@Composable
fun RemoteSettingsScreen(link: CameraLink, onRemove: () -> Unit, onBack: () -> Unit) = Screen {
    val state by link.state.whileVisible()
    val scope = rememberCoroutineScope()
    var settings by remember(link) { mutableStateOf<RemoteSettings?>(null) }
    var problem by remember(link) { mutableStateOf<String?>(null) }
    var askRemove by remember { mutableStateOf(false) }

    WhileVisible(link) {
        while (settings == null) {
            try {
                settings = link.client.settings()
                problem = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = if (e is CameraHttpException && e.status == 401) "${link.name} has a new code. Scan it again."
                else "Can't reach ${link.name}."
                delay(5_000)
            }
        }
    }

    TopBar(link.name, onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        problem?.let { Note(it, Modifier.padding(16.dp), danger = true) }
        val s = settings
        if (s == null) {
            if (problem == null) Note("Loading", Modifier.padding(16.dp))
        } else {
            SharedSettings(s) { change ->
                scope.launch {
                    try {
                        settings = link.client.changeSettings(change)
                        problem = null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The rows keep showing the camera's real values.
                        problem = "Not saved. ${if (e is CameraHttpException) e.message else "Can't reach ${link.name}."}"
                    }
                }
            }
            ValueRow("Sound", if (s.recordAudio) "On" else "Off")
            Line()
            ValueRow("Google Drive", if (s.driveConnected) "Connected" else "Not connected")
            Note("Change sound and Google Drive on the camera phone.", Modifier.padding(horizontal = 16.dp))
        }
        (state as? LinkState.Online)?.status?.let {
            GroupTitle("Camera phone")
            ValueRow("Battery", "${it.batteryPercent}%, ${it.batteryTemperature.roundToInt()} °C")
            Line()
            ValueRow("Clips on the phone", "${formatBytes(it.storageUsed)} of ${formatBytes(it.storageLimit)}")
        }
        QuietButton("Remove this camera", Modifier.padding(16.dp), danger = true) { askRemove = true }
    }
    if (askRemove) Confirm(
        "Remove ${link.name}?", "This phone stops showing it. The camera keeps recording.", "Remove", { askRemove = false }, onRemove
    )
}

/** The settings that a camera phone and its viewers can both change. */
@Composable
private fun SharedSettings(s: RemoteSettings, onChange: (RemoteSettingsChange) -> Unit) {
    TextRow(
        "Name", s.cameraName, check = { if (RemoteSettingsChange.cleanName(it) == null) "Type a name" else null }
    ) { onChange(RemoteSettingsChange(cameraName = RemoteSettingsChange.cleanName(it))) }
    GroupTitle("Recording")
    ChoiceRow("Save", listOf(RecordMode.MOTION to "Motion clips only", RecordMode.CONTINUOUS to "Everything"), s.recordMode) {
        onChange(RemoteSettingsChange(recordMode = it))
    }
    Line()
    val levels = listOf(0.4f to "Low", 0.7f to "Medium", 0.9f to "High")
    ChoiceRow("Motion sensitivity", levels, levels.minBy { abs(it.first - s.motionSensitivity) }.first) {
        onChange(RemoteSettingsChange(motionSensitivity = it))
    }
    Line()
    ChoiceRow("Video quality", VideoQuality.entries.map { it to it.label }, s.videoQuality) { onChange(RemoteSettingsChange(videoQuality = it)) }
    Line()
    ChoiceRow("Alerts", listOf(true to "People only", false to "People and motion"), s.alertsPeopleOnly) {
        onChange(RemoteSettingsChange(alertsPeopleOnly = it))
    }
    GroupTitle("Google Drive")
    ChoiceRow(
        "Delete clips after", listOf(7 to "7 days", 14 to "14 days", 30 to "30 days", 0 to "Never"), s.driveKeepDays,
        shown = if (s.driveKeepDays == 0) "Never" else "${s.driveKeepDays} days"
    ) { onChange(RemoteSettingsChange(driveKeepDays = it)) }
    Line()
    ChoiceRow(
        "Space limit", listOf(5 to "5 GB", 10 to "10 GB", 25 to "25 GB", 50 to "50 GB", 0 to "No limit"), s.driveMaxGb,
        shown = if (s.driveMaxGb == 0) "No limit" else "${s.driveMaxGb} GB"
    ) { onChange(RemoteSettingsChange(driveMaxGb = it)) }
    Line()
}

/** Settings on the camera phone itself. */
@SuppressLint("BatteryLife") // a camera that Android puts to sleep is not a camera
@Composable
fun CameraSettingsScreen(prefs: PerchPreferences, streamState: StreamState, onBecomeViewer: () -> Unit, onBack: () -> Unit) = Screen {
    val context = LocalContext.current
    val s by prefs.settingsFlow.collectAsState()
    var askViewer by remember { mutableStateOf(false) }
    var askSound by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) prefs.updateSettings { it.copy(recordAudio = true) }
    }
    val used by remember { PerchApp.instance.database.recordingDao().getTotalStorageUsed() }.collectAsState(0L)
    var unrestricted by remember { mutableStateOf(true) }
    WhileVisible {
        unrestricted = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)
    }

    TopBar("Settings", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        SharedSettings(RemoteSettings.from(s)) { change -> prefs.updateSettings(change::applyTo) }
        DriveSection(prefs, s)

        GroupTitle("This phone")
        SwitchRow("Record sound", s.recordAudio) { on ->
            if (on) askSound = true else prefs.updateSettings { it.copy(recordAudio = false) }
        }
        Line()
        ChoiceRow(
            "Space for clips", listOf(2, 4, 8, 16, 32, 64).map { it to "$it GB" }, s.maxStorageGb,
            shown = "${formatBytes(used ?: 0)} of ${s.maxStorageGb} GB"
        ) { gb -> prefs.updateSettings { it.copy(maxStorageGb = gb) } }
        Note("When it is full, Perch deletes the oldest clips from this phone. Clips that are already in Drive go first.", Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp))
        Line()
        SwitchRow("Start after a restart", s.autoStartOnBoot) { on -> prefs.updateSettings { it.copy(autoStartOnBoot = on) } }
        if (!unrestricted) {
            Line()
            ValueRow("Battery saving", "Can stop Perch") {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
                }.onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
            }
        }
        Line()
        ValueRow("Use it as", "Camera") { askViewer = true }

        GroupTitle("Advanced")
        if (!advanced) ValueRow("More settings", "Show") { advanced = true } else AdvancedSection(prefs, s, streamState)
        Spacer(Modifier.height(24.dp))
    }

    if (askSound) Confirm(
        "Record sound?",
        "In many places it is against the law to record people's conversations without their consent, even at home. Tell people that this camera records sound.",
        "Record sound", { askSound = false }
    ) {
        if (PermissionHelper.hasAudioPermission(context)) prefs.updateSettings { it.copy(recordAudio = true) }
        else microphone.launch(Manifest.permission.RECORD_AUDIO)
    }
    if (askViewer) Confirm(
        "Stop being a camera?", "Recording stops. The clips stay on this phone and in Drive.", "Use as viewer", { askViewer = false }, onBecomeViewer
    )
}

@Composable
private fun DriveSection(prefs: PerchPreferences, s: PerchSettings) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connector = remember { DriveConnector(context) }
    val backup by remember { BackupStatusStore.get(context).status }.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var account by remember { mutableStateOf<String?>(null) }
    var askDisconnect by remember { mutableStateOf(false) }
    // The launchers call back into connect(), which in turn launches them.
    val connect = remember { mutableStateOf<(String) -> Unit>({}) }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val a = account
        if (r.resultCode == Activity.RESULT_OK && a != null) connect.value(a) else {
            busy = false
            error = "Google Drive access was not allowed."
        }
    }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val a = r.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        if (r.resultCode == Activity.RESULT_OK && !a.isNullOrBlank()) connect.value(a)
    }
    SideEffect {
        connect.value = { a ->
            busy = true
            error = null
            account = a
            scope.launch {
                when (val outcome = connector.connect(a)) {
                    is ConnectOutcome.Connected -> busy = false
                    is ConnectOutcome.NeedsConsent -> consent.launch(outcome.intent)
                    is ConnectOutcome.Error -> { busy = false; error = outcome.message }
                }
            }
        }
    }

    if (!s.googleDriveConnected) {
        Note("Perch saves clips in a \"Perch Recordings\" folder in your Drive. It can see only the files it made.", Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
        MainButton(if (busy) "Connecting" else "Connect Google Drive", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), enabled = !busy) {
            choose.launch(DriveApiHelper.credential(context).newChooseAccountIntent())
        }
    } else {
        ValueRow("Account", s.googleDriveAccount)
        Line()
        val total = backup.quotaTotalBytes
        backup.quotaUsedBytes?.let { used ->
            ValueRow("Drive space used", if (total != null && total > 0) "${formatBytes(used)} of ${formatBytes(total)}" else formatBytes(used))
            Line()
        }
        SwitchRow("Save clips to Drive", s.autoUpload) { on -> prefs.updateSettings { it.copy(autoUpload = on) } }
        Line()
        SwitchRow("Only on Wi-Fi", s.wifiOnly) { on -> prefs.updateSettings { it.copy(wifiOnly = on) } }
        Line()
        if (backup.driveFull) Note("Your Google Drive is full. Delete files there, or set a lower space limit above.", Modifier.padding(16.dp), danger = true)
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (backup.needsAuth) MainButton(if (busy) "Connecting" else "Sign in again", enabled = !busy) { connect.value(s.googleDriveAccount) }
            QuietButton("Disconnect Drive") { askDisconnect = true }
        }
    }
    error?.let { Note(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), danger = true) }
    if (askDisconnect) Confirm(
        "Disconnect Google Drive?", "New clips stay on this phone only. Clips already in Drive stay there and are no longer deleted automatically.",
        "Disconnect", { askDisconnect = false }
    ) { connector.disconnect() }
}

@Composable
private fun AdvancedSection(prefs: PerchPreferences, s: PerchSettings, streamState: StreamState) {
    SwitchRow("Record video", s.continuousRecording, "Off: viewers can watch live, but nothing is saved.") { on ->
        prefs.updateSettings { it.copy(continuousRecording = on) }
    }
    Line()
    ChoiceRow("Longest clip", listOf(1, 2, 5, 10, 15, 30).map { it to if (it == 1) "1 minute" else "$it minutes" }, s.segmentDurationMinutes) { m ->
        prefs.updateSettings { it.copy(segmentDurationMinutes = m) }
    }
    Line()
    SwitchRow("Notice motion", s.motionDetectionEnabled) { on -> prefs.updateSettings { it.copy(motionDetectionEnabled = on) } }
    Line()
    SwitchRow("Notice people", s.faceDetectionEnabled, "Perch sees a person when their face is visible.") { on ->
        prefs.updateSettings { it.copy(faceDetectionEnabled = on) }
    }
    Line()
    SwitchRow("Show alerts on this phone", s.pushNotificationsEnabled) { on -> prefs.updateSettings { it.copy(pushNotificationsEnabled = on) } }
    Line()
    SwitchRow("Delete from phone after saving to Drive", s.deleteAfterUpload, "Viewers can then open those clips only in Google Drive.") { on ->
        prefs.updateSettings { it.copy(deleteAfterUpload = on) }
    }
    Line()
    ChoiceRow("Save to Drive every", listOf(15, 30, 60).map { it to "$it minutes" }, s.uploadIntervalMinutes) { m ->
        prefs.updateSettings { it.copy(uploadIntervalMinutes = m) }
    }
    Line()
    SwitchRow("Also send live video to a server", s.streamingEnabled, "Not needed to watch on your own phones. See docs/STREAMING_SETUP.md.") { on ->
        prefs.updateSettings { it.copy(streamingEnabled = on) }
    }
    if (s.streamingEnabled) {
        ValueRow(
            "Server",
            when {
                s.streamWhipUrl.isBlank() -> "Needs an address"
                streamState == StreamState.LIVE -> "Live"
                streamState == StreamState.RECONNECTING -> "Can't reach it"
                else -> "Connecting"
            }
        )
        TextRow("Server address", s.streamWhipUrl, shown = s.streamWhipUrl.ifBlank { "Set" }, hint = "http://192.168.1.100:8889/perch/whip") { url ->
            prefs.updateSettings { it.copy(streamWhipUrl = url) }
        }
        TextRow(
            "Server password", s.streamCredential, shown = if (s.streamCredential.isBlank()) "Not set" else "Saved", hint = "user:password",
            transformation = PasswordVisualTransformation()
        ) { c -> prefs.updateSettings { it.copy(streamCredential = c) } }
        if (s.streamCredential.isBlank()) Note("Without a password, anyone on your network may be able to watch from that server.", Modifier.padding(horizontal = 16.dp), danger = true)
    }
}

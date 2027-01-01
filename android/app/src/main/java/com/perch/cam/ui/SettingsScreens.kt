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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.perch.cam.away.PerchService
import com.perch.cam.receiver.HandsFree
import com.perch.cam.backup.BackupScheduler
import com.perch.cam.backup.BackupStatusStore
import com.perch.cam.backup.DriveConnector
import com.perch.cam.control.RemoteSettings
import com.perch.cam.camera.NightMode
import com.perch.cam.data.ViewerAlerts
import com.perch.cam.voice.SavedMessage
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordMode
import com.perch.cam.data.VideoQuality
import com.perch.cam.streaming.StreamState
import com.perch.cam.util.PermissionHelper
import com.perch.cam.util.formatBytes
import com.perch.cam.viewer.CameraClient
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.LinkState
import com.perch.cam.viewer.viewerAccess
import com.perch.cam.viewer.viewerErrorMessage
import com.perch.cam.voice.MessageStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Settings on a viewer phone: the cameras. */
@Composable
fun ViewerSettingsScreen(
    prefs: PerchPreferences, links: List<CameraLink>, onCamera: (CameraLink) -> Unit, onAdd: () -> Unit,
    onDrive: () -> Unit, onBecomeCamera: () -> Unit, onBack: () -> Unit
) = Screen {
    val context = LocalContext.current
    val s by prefs.settingsFlow.collectAsState()
    var askCamera by remember { mutableStateOf(false) }
    var allowed by remember { mutableStateOf(true) }
    var unrestricted by remember { mutableStateOf(true) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> allowed = ok; if (!ok) openNotificationSettings(context) }
    WhileVisible {
        allowed = PermissionHelper.hasNotificationPermission(context) && NotificationManagerCompat.from(context).areNotificationsEnabled()
        unrestricted = isUnrestricted(context)
    }
    TopBar("Settings", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        if (s.googleDriveConnected) QuietButton("Drive on this phone", Modifier.padding(16.dp), onClick = onDrive)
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
        GroupTitle("Alerts on this phone")
        ChoiceRow(
            "Tell me about", listOf(ViewerAlerts.ALL to "People and motion", ViewerAlerts.PEOPLE to "People only", ViewerAlerts.OFF to "Nothing"), s.viewerAlerts
        ) { choice -> prefs.updateSettings { it.copy(viewerAlerts = choice) } }
        if (s.viewerAlerts != ViewerAlerts.OFF) {
            SwitchRow("Alerts away from home", s.remoteAlerts, "Keep an encrypted connection to each remote camera. This uses more battery and data.") { on ->
                prefs.updateSettings { it.copy(remoteAlerts = on) }
            }
            Note("Perch warns you after 2 minutes without a connection. Android battery saving can delay alerts.", Modifier.padding(16.dp))
        }
        CloudAccount()
        PushOptions()
        ViewerOptions()
        if (s.viewerAlerts != ViewerAlerts.OFF && !allowed) {
            Line()
            ValueRow("Notifications", "Blocked. Allow") {
                if (PermissionHelper.hasNotificationPermission(context)) openNotificationSettings(context) else ask.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (s.viewerAlerts != ViewerAlerts.OFF && !unrestricted) {
            Line()
            ValueRow("Battery saving", "Can delay alerts. Change") { askUnrestricted(context) }
        }
        GroupTitle("This phone")
        ValueRow("Use it as", "Viewer") { askCamera = true }
        Spacer(Modifier.height(24.dp))
    }
    if (askCamera) Confirm(
        "Make this phone a camera?", "It starts to record. The cameras you added stay saved.", "Make it a camera", { askCamera = false }, onBecomeCamera
    )
}

/** One opening of remote settings. All operations, including retries, check the same pairing and poll. */
internal class RemoteSettingsSession(
    val states: StateFlow<LinkState>,
    val revisions: StateFlow<Long>,
    val revision: Long,
    val ownerCode: () -> Boolean,
    private val readSettings: suspend () -> RemoteSettings,
    private val writeSettings: suspend (Map<String, Any?>) -> RemoteSettings,
    private val readMessages: suspend () -> List<SavedMessage>,
    private val readFamily: suspend () -> CameraClient.Family,
    private val revoke: suspend (String) -> Unit
) {
    private var closed by mutableStateOf(false)
    private val writes = Mutex()
    private var latest = 0
    var settings by mutableStateOf<RemoteSettings?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    val messages = SettingsMessages { request(readMessages) }

    fun allowed(state: LinkState = states.value) =
        !closed && ownerCode() && revisions.value == revision && !state.deniesOwner(revision)

    fun online(): Boolean {
        val state = states.value
        return state is LinkState.Online && allowed(state)
    }

    fun close() {
        closed = true
        settings = null
        problem = null
        messages.clear()
    }

    private suspend fun <T> request(action: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        if (!online()) throw CancellationException()
        val result = try {
            action()
        } catch (e: CameraHttpException) {
            if (e.deniesAccess) {
                close()
                throw CancellationException()
            }
            throw e
        }
        currentCoroutineContext().ensureActive()
        if (!allowed()) throw CancellationException()
        return result
    }

    suspend fun family(remove: String? = null): CameraClient.Family {
        if (remove != null) request { revoke(remove) }
        // Recheck access immediately. If offline, leave the list for manual retry without keeping the poll alive.
        return request(readFamily)
    }

    // An older read cannot undo a change, and a stale failure cannot start another retry loop.
    private suspend fun update(attempt: Int, action: suspend () -> RemoteSettings): Boolean {
        try {
            val result = request(action)
            if (attempt == latest) {
                settings = result
                problem = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (attempt == latest && allowed()) {
                problem = viewerErrorMessage(e)
                return true
            }
        }
        return false
    }

    suspend fun load() {
        while (online()) {
            // A refresh must not supersede a pending write. A later edit can still supersede a slow read.
            val attempt = writes.withLock { ++latest }
            if (!update(attempt, readSettings)) return
            delay(5_000)
            if (attempt != latest) return
        }
    }

    suspend fun change(fields: Map<String, Any?>) {
        // Each reply contains the complete settings. Send edits in order and recheck access after waiting.
        writes.withLock {
            update(++latest) { writeSettings(fields) }
        }
    }
}

@Composable
internal fun RemoteSettingsScreen(
    link: CameraLink, revision: Long, onMessages: () -> Unit, onRecordings: () -> Unit,
    onRemove: () -> Unit, onBack: () -> Unit
) {
    val session = remember(link, revision) {
        RemoteSettingsSession(
            link.state, link.client.ownerRevision, revision, link::hasOwnerCode, link.client::settings,
            link.client::changeSettings, link.client::messages, link.client::family, link.client::revoke
        )
    }
    RemoteSettingsContent(session, link.name, onMessages, onRecordings, onRemove, onBack)
}

@Composable
internal fun RemoteSettingsContent(
    session: RemoteSettingsSession, name: String, onMessages: () -> Unit,
    onRecordings: () -> Unit, onRemove: () -> Unit, onBack: () -> Unit
) = key(session) {
    val state by session.states.whileVisible()
    val revision by session.revisions.collectAsState()
    val connected = state as? LinkState.Online
    val access = viewerAccess(connected?.status?.access, !session.ownerCode())
    val allowed = revision == session.revision && session.allowed(state) && session.allowed()
    // Keep an already verified page through a lost connection. Offline alone never grants access.
    var verified by remember { mutableStateOf(false) }
    val online = allowed && access == "owner" && session.online()
    if (online) SideEffect { verified = true }
    var askRemove by remember { mutableStateOf(false) }
    Screen {
        TopBar(name, onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (allowed && (online || verified)) {
                OwnerSettings(session, connected?.takeIf { online }, onMessages, onRecordings)
            } else {
                val note = when {
                    state == LinkState.SignedOut -> "Signed out of this camera. Scan the camera code again."
                    access == "clips" -> "Family access · Live video and clips"
                    access == "live" -> "Family access · Live video only"
                    !allowed -> "Connect as the camera owner to change settings."
                    state == LinkState.Connecting -> "Connecting"
                    else -> "Camera offline. Waiting to reconnect…"
                }
                Note(note, Modifier.padding(16.dp))
            }
            QuietButton("Remove this camera", Modifier.padding(16.dp), danger = true) { askRemove = true }
        }
        if (askRemove) Confirm(
            "Remove $name?", "This phone stops showing it. The camera keeps recording.", "Remove",
            { askRemove = false }, onRemove
        )
    }
}

@Composable
private fun OwnerSettings(
    session: RemoteSettingsSession, connected: LinkState.Online?,
    onMessages: () -> Unit, onRecordings: () -> Unit
) {
    // Dispose the complete owner subtree, including dialogs, the family list and its coroutine scope.
    DisposableEffect(session) { onDispose { session.close() } }
    val online = connected != null
    val scope = key(online) { rememberCoroutineScope() }
    fun change(fields: Map<String, Any?>) {
        if (online && session.online()) scope.launch { session.change(fields) }
    }
    if (connected != null) {
        WhileVisible(session) { session.load() }
        CameraHealth(connected.status, connected.remote)
        ValueRow("Recordings", "Open") { if (session.online()) onRecordings() }
    } else {
        Note("Camera offline. Changes are unavailable until it reconnects.", Modifier.padding(16.dp))
    }
    session.problem?.let { Note(it, Modifier.padding(16.dp), danger = true) }
    val settings = session.settings
    if (settings == null) {
        if (online && session.problem == null) Note("Loading", Modifier.padding(16.dp))
        return
    }
    FamilyManagement(session, online)
    // A confirmation opened before an outage cannot submit when connectivity returns.
    key(online) {
        CompositionLocalProvider(LocalSettingsEnabled provides online) {
            SharedSettings(
                settings, connected?.status?.supportedQualities.orEmpty(), session.messages,
                { if (online && session.online()) onMessages() }
            ) { wanted -> change(RemoteSettings.difference(settings.values, wanted)) }
        }
    }
    ValueRow("Account", if (settings.driveConnected) "Connected" else "Not connected")
    Note("Connect Google Drive on the camera phone.", Modifier.padding(horizontal = 16.dp))
    if (online) {
        GroupTitle("Camera phone")
        SwitchRow("Alerts on the camera phone too", settings.values.pushNotificationsEnabled) { on ->
            change(mapOf("cameraNotifications" to on))
        }
    }
}

internal class SettingsMessages(private val read: suspend () -> List<SavedMessage>) {
    var rows by mutableStateOf<List<SavedMessage>?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    fun canToggleGreeting(enabled: Boolean) = enabled || !rows.isNullOrEmpty()

    private var revision = 0

    fun clear() {
        revision++
        rows = null
        failed = false
    }

    suspend fun refresh() {
        clear()
        val attempt = revision
        try {
            val result = read()
            if (attempt == revision) rows = result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (attempt == revision) failed = true
        }
    }
}

/** The settings that a camera phone and its viewers can both change. */
@Composable
private fun SharedSettings(
    remote: RemoteSettings, supported: List<String>, messages: SettingsMessages, onMessages: () -> Unit,
    onChange: (PerchSettings) -> Unit
) {
    val online = LocalSettingsEnabled.current
    var retry by remember(messages) { mutableStateOf(0) }
    if (online) WhileVisible(messages, retry) { messages.refresh() }
    val rows = messages.rows
    val s = remote.values
    var askSound by remember { mutableStateOf(false) }
    TextRow(
        "Name", s.cameraName, check = { if (RemoteSettings.cleanName(it) == null) "Type a name" else null }
    ) { name -> RemoteSettings.cleanName(name)?.let { onChange(s.copy(cameraName = it)) } }

    GroupTitle("Recording")
    ChoiceRow("Save", listOf(RecordMode.MOTION to "Motion clips only", RecordMode.CONTINUOUS to "Everything"), s.recordMode) { onChange(s.copy(recordMode = it)) }
    Line()
    val qualities = VideoQuality.entries.filter { supported.isEmpty() || it.label in supported || it == s.videoQuality }
    ChoiceRow("Video quality", qualities.map { it to "${it.label}, ${megabytes(it)} MB a minute" }, s.videoQuality, shown = s.videoQuality.label) {
        onChange(s.copy(videoQuality = it))
    }
    if (s.driveMaxGb > 0 && s.videoQuality > VideoQuality.FHD) Note(
        "${s.videoQuality.label} fills ${s.driveMaxGb} GB in Google Drive after about ${playLength(s.driveMaxGb * 1_000L / megabytes(s.videoQuality))} of clips. Then the oldest are deleted.",
        Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp)
    )
    Line()
    ChoiceRow(
        "Space for clips", listOf(2, 4, 8, 16, 32, 64).map { it to "$it GB" }, s.maxStorageGb, shown = "${s.maxStorageGb} GB"
    ) { onChange(s.copy(maxStorageGb = it)) }

    GroupTitle("What it notices")
    SwitchRow("Motion", s.motionDetectionEnabled) { onChange(s.copy(motionDetectionEnabled = it)) }
    if (s.motionDetectionEnabled) {
        Line()
        val levels = listOf(0.4f to "Low", 0.7f to "Medium", 0.9f to "High")
        ChoiceRow("Sensitivity", levels, levels.minBy { abs(it.first - s.motionSensitivity) }.first) { onChange(s.copy(motionSensitivity = it)) }
        Line()
        SwitchRow("People, pets and vehicles", s.objectDetectionEnabled, "The camera phone works this out itself. No picture leaves it.") {
            onChange(s.copy(objectDetectionEnabled = it))
        }
    }

    GroupTitle("Night")
    ChoiceRow("Night view", listOf(NightMode.AUTO to "Automatic", NightMode.ON to "Always on", NightMode.OFF to "Off"), s.nightMode) { onChange(s.copy(nightMode = it)) }
    Line()
    SwitchRow("Light for people", s.nightLight, "In the dark, the flashlight goes on while a person is in view.") { onChange(s.copy(nightLight = it)) }

    GroupTitle("Greeting")
    if (messages.canToggleGreeting(s.greetingEnabled)) {
        SwitchRow("Speak to people who stay", s.greetingEnabled) { onChange(s.copy(greetingEnabled = it)) }
    } else {
        ValueRow("Speak to people who stay", "Off", enabled = false)
    }
    if (s.greetingEnabled) {
        Line()
        val delays = listOf(5, 10, 15, 30, 60, 120)
        ChoiceRow("After", delays.map { it to seconds(it) }, s.greetingDelaySeconds, shown = seconds(s.greetingDelaySeconds)) { onChange(s.copy(greetingDelaySeconds = it)) }
        if (!rows.isNullOrEmpty()) {
            Line()
            val selected = rows.firstOrNull { it.id == s.greetingMessageId }
            ChoiceRow("It says", rows.map { it.id to it.name }, s.greetingMessageId, shown = selected?.name ?: "Choose") {
                onChange(s.copy(greetingMessageId = it))
            }
        }
        Line()
        SwitchRow(
            "Visitors can leave a message", s.takeMessages,
            if (remote.micAllowed) "After the greeting and a tone, it records for up to 30 seconds." else "Allow the microphone on the camera phone first."
        ) { onChange(s.copy(takeMessages = it)) }
    }
    Line()
    if (messages.failed) {
        Note("Could not load saved messages.", Modifier.padding(horizontal = 16.dp), danger = true)
        QuietButton("Retry", Modifier.padding(horizontal = 16.dp), enabled = online) { retry++ }
    }
    val count = when {
        messages.failed -> "Unavailable"
        rows == null -> "Loading"
        else -> rows.size.toString()
    }
    ValueRow("Stored messages", count, enabled = online, onClick = onMessages)

    GroupTitle("Sound")
    if (!remote.micAllowed) Note("The microphone is not allowed on the camera phone, so it cannot send or record sound.", Modifier.padding(horizontal = 16.dp).padding(bottom = 6.dp), danger = true)
    SwitchRow("Viewers can listen", s.viewersCanHear) { onChange(s.copy(viewersCanHear = it)) }
    Line()
    SwitchRow("Record sound in clips", s.recordAudio) { on -> if (on) askSound = true else onChange(s.copy(recordAudio = false)) }
    Line()
    var volume by remember(s.speakerVolume) { mutableStateOf(s.speakerVolume.toFloat()) }
    SliderRow("Speaker volume", volume, 10f..100f, "${volume.roundToInt()}%", onDone = { onChange(s.copy(speakerVolume = volume.roundToInt())) }) { volume = it }

    GroupTitle("Google Drive")
    ChoiceRow(
        "Delete clips after", listOf(7 to "7 days", 14 to "14 days", 30 to "30 days", 0 to "Never"), s.driveKeepDays,
        shown = if (s.driveKeepDays == 0) "Never" else "${s.driveKeepDays} days"
    ) { onChange(s.copy(driveKeepDays = it)) }
    Line()
    ChoiceRow(
        "Space limit", listOf(5 to "5 GB", 10 to "10 GB", 25 to "25 GB", 50 to "50 GB", 0 to "No limit"), s.driveMaxGb,
        shown = if (s.driveMaxGb == 0) "No limit" else "${s.driveMaxGb} GB"
    ) { onChange(s.copy(driveMaxGb = it)) }
    Line()

    if (askSound) Confirm(
        "Record sound?",
        "In many places it is against the law to record people's conversations without their consent, even at home. Tell people that this camera records sound.",
        "Record sound", { askSound = false }
    ) { onChange(s.copy(recordAudio = true)) }
}

private fun megabytes(q: VideoQuality): Int = (q.bytesPerSegment(1) / 1_000_000).toInt()

private fun seconds(s: Int): String = if (s < 60) "$s seconds" else if (s == 60) "1 minute" else "${s / 60} minutes"

private fun playLength(minutes: Long): String = if (minutes < 120) "$minutes minutes" else "${minutes / 60} hours"

/** Settings on the camera phone itself. */
@SuppressLint("BatteryLife") // a camera that Android puts to sleep is not a camera
@Composable
fun CameraSettingsScreen(
    prefs: PerchPreferences, streamState: StreamState, supported: List<String>, onMicrophone: () -> Unit, onMessages: () -> Unit,
    onBecomeViewer: () -> Unit, onBack: () -> Unit
) = Screen {
    val context = LocalContext.current
    val s by prefs.settingsFlow.collectAsState()
    var askViewer by remember { mutableStateOf(false) }
    var micAllowed by remember { mutableStateOf(PermissionHelper.hasAudioPermission(context)) }
    val messages = remember(context) {
        SettingsMessages { withContext(Dispatchers.IO) { MessageStore.of(context).checkedMessages() } }
    }
    var advanced by remember { mutableStateOf(false) }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        micAllowed = ok
        if (ok) onMicrophone() else openAppSettings(context)
    }
    val used by remember { PerchApp.instance.database.recordingDao().getTotalStorageUsed() }.collectAsState(0L)
    var unrestricted by remember { mutableStateOf(true) }
    var opensItself by remember { mutableStateOf(true) }
    WhileVisible {
        unrestricted = isUnrestricted(context)
        opensItself = HandsFree.isAllowed(context)
        micAllowed = PermissionHelper.hasAudioPermission(context)
    }

    TopBar("Settings", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        if (!micAllowed) {
            Note("Allow the microphone to hear visitors and talk with them.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            MainButton("Allow microphone", Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) { microphone.launch(Manifest.permission.RECORD_AUDIO) }
        }
        SharedSettings(RemoteSettings(s, micAllowed, s.googleDriveConnected), supported, messages, onMessages) { wanted ->
            // Only what was changed here: a viewer can change something else at the same moment.
            when (val change = RemoteSettings.parse(RemoteSettings.difference(s, wanted))) {
                is RemoteSettings.Parsed.Valid -> prefs.updateSettings(change.change)
                is RemoteSettings.Parsed.Invalid -> Unit
            }
        }
        var expandDetection by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
        GroupTitle("Detection and power")
        ValueRow("Zones, deliveries and schedules", if (expandDetection) "Hide" else "Edit") {
            expandDetection = !expandDetection
        }
        if (expandDetection) DetectionOptions()
        val soundStore = remember { context.getSharedPreferences("sound_options", Context.MODE_PRIVATE) }
        var sounds by remember { mutableStateOf(soundStore.getBoolean("enabled", false)) }
        SwitchRow("Sound alerts", sounds, "Listen on this phone for barking, breaking sounds and alarms. Sound samples stay in memory. This can miss sounds or give false alerts.") {
            sounds = it
            soundStore.edit().putBoolean("enabled", it).apply()
        }
        if (sounds) Note(when {
            !micAllowed -> "Allow the microphone to start sound alerts."
            s.recordAudio || s.takeMessages -> "Turn off clip audio and visitor recording to free the microphone."
            else -> "Sound alerts pause during calls, greetings, overheating or paused recording. Keep dedicated alarms in use."
        }, Modifier.padding(16.dp))
        DriveSection(prefs, s)
        var showProtection by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
        ValueRow("Encryption and recovery", if (showProtection) "Hide" else "Open") { showProtection = !showProtection }
        if (showProtection) BackupProtection()
        CloudAccount()
        PushOptions()

        GroupTitle("This phone")
        ValueRow("Clips on this phone", "${formatBytes(used ?: 0)} of ${s.maxStorageGb} GB")
        Note("When it is full, Perch deletes the oldest clips from this phone. Clips that are already in Drive go first.", Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp))
        Line()
        SwitchRow("Start after a restart", s.autoStartOnBoot) { on -> prefs.updateSettings { it.copy(autoStartOnBoot = on) } }
        if (s.autoStartOnBoot && !opensItself) {
            Line()
            ValueRow("Start without a tap", "Allow") { HandsFree.askPermission(context) }
            Note("Android starts the camera only for an app on screen. Allow Perch to display over other apps, and it opens by itself after a restart.", Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp))
        }
        if (PerchService.address != null) {
            Line()
            SwitchRow("Watch from anywhere", s.awayEnabled, "Off: only viewers on this Wi-Fi or in your own private network reach this camera.") { on ->
                prefs.updateSettings { it.copy(awayEnabled = on) }
            }
        }
        if (!unrestricted) {
            Line()
            ValueRow("Battery saving", "Can stop Perch") { askUnrestricted(context) }
        }
        Line()
        ValueRow("Use it as", "Camera") { askViewer = true }

        GroupTitle("Advanced")
        if (!advanced) ValueRow("More settings", "Show") { advanced = true } else AdvancedSection(prefs, s, streamState)
        Spacer(Modifier.height(24.dp))
    }

    if (askViewer) Confirm(
        "Stop being a camera?", "Recording stops. The clips stay on this phone and in Drive.", "Use as viewer", { askViewer = false }, onBecomeViewer
    )
}

@Composable
internal fun LocalDriveScreen(prefs: PerchPreferences, s: PerchSettings, onBack: () -> Unit) = Screen {
    TopBar("Drive on this phone", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        Note("These settings only affect clips stored on this phone. Paired cameras keep their own settings.", Modifier.padding(16.dp))
        DriveSection(prefs, s, viewer = true)
    }
}

@Composable
private fun DriveSection(prefs: PerchPreferences, s: PerchSettings, viewer: Boolean = false) {
    val context = LocalContext.current
    val connector = remember { DriveConnector(context) }
    val backup by remember { BackupStatusStore.get(context).status }.collectAsState()
    // Only the opaque request ID survives viewer lock. The connector holds the account in memory.
    var request by rememberSaveable { mutableStateOf<String?>(null) }
    val active by connector.active.collectAsState()
    val busy = request != null && request == active
    var error by remember { mutableStateOf<String?>(null) }
    var askDisconnect by remember { mutableStateOf(false) }

    fun submit(start: () -> String?) {
        // Read the live value too, in case two taps arrive before recomposition.
        if (askDisconnect || (request != null && request == connector.active.value)) return
        error = null
        request = start()
    }

    request?.takeIf { it == active }?.let { id ->
        // A new launcher registration prevents an old Android result from taking a newer ID.
        key(id) {
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
                val next = connector.result(id, r.resultCode == Activity.RESULT_OK,
                    r.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)) {
                    error = "Google Drive access was not allowed."
                }
                if (request == id) request = next
            }
            LaunchedEffect(id) {
                val handled = connector.launchIfNeeded(id, open = { launcher.launch(it) }) { message ->
                    if (request == id) {
                        request = null
                        error = message
                    }
                }
                if (!handled) connector.connect(id, consent = { request = it }, error = { error = it })
            }
        }
    }

    if (!s.googleDriveConnected) {
        Note("Perch saves clips in a \"Perch Recordings\" folder in your Drive. It can see only the files it made.", Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
        MainButton(if (busy) "Connecting" else "Connect Google Drive", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), enabled = !busy) {
            submit { connector.pick() }
        }
    } else {
        ValueRow("Account", s.googleDriveAccount)
        Line()
        val total = backup.quotaTotalBytes
        backup.quotaUsedBytes?.let { used ->
            ValueRow("Drive space used", if (total != null && total > 0) "${formatBytes(used)} of ${formatBytes(total)}" else formatBytes(used))
            Line()
        }
        fun updateBackup(change: (PerchSettings) -> PerchSettings) {
            prefs.updateSettings(change)
            if (viewer) BackupScheduler(context.applicationContext).onViewerBackupChanged()
        }
        SwitchRow("Save clips to Drive", s.autoUpload) { on -> updateBackup { it.copy(autoUpload = on) } }
        Line()
        SwitchRow("Only on Wi-Fi", s.wifiOnly) { on -> updateBackup { it.copy(wifiOnly = on) } }
        Line()
        if (backup.driveFull) Note(
            if (viewer) "Your Google Drive is full. Free up space in Google Drive."
            else "Your Google Drive is full. Delete files there, or set a lower space limit above.",
            Modifier.padding(16.dp), danger = true
        )
        DriveActions(
            viewer = viewer,
            needsAuth = backup.needsAuth,
            busy = busy,
            onSignIn = { submit { connector.reauthorize(s.googleDriveAccount) } },
            onDisconnect = { if (request == null || request != connector.active.value) askDisconnect = true }
        )
    }
    error?.let { Note(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), danger = true) }
    if (askDisconnect) Confirm(
        "Disconnect Google Drive?", "New clips stay on this phone only. Clips already in Drive stay there and are no longer deleted automatically.",
        "Disconnect", { askDisconnect = false }
    ) { connector.disconnect() }
}

@Composable
internal fun DriveActions(
    viewer: Boolean,
    needsAuth: Boolean,
    busy: Boolean,
    onSignIn: () -> Unit,
    onDisconnect: () -> Unit
) {
    Column(
        Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (viewer || needsAuth) {
            MainButton(if (busy) "Connecting" else "Sign in again", Modifier.fillMaxWidth(), enabled = !busy, onClick = onSignIn)
        }
        QuietButton("Disconnect Drive", Modifier.fillMaxWidth(), enabled = !busy, onClick = onDisconnect)
    }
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
    SwitchRow("Show alerts on this phone", s.pushNotificationsEnabled) { on -> prefs.updateSettings { it.copy(pushNotificationsEnabled = on) } }
    Line()
    if (s.pushNotificationsEnabled) {
        ChoiceRow("Alerts on this phone", listOf(true to "People only", false to "People and motion"), s.alertsPeopleOnly) { v ->
            prefs.updateSettings { it.copy(alertsPeopleOnly = v) }
        }
        Line()
    }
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

private fun isUnrestricted(context: Context): Boolean =
    (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)

@SuppressLint("BatteryLife") // a phone that sleeps through alerts is no use
private fun askUnrestricted(context: Context) {
    runCatching {
        context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
    }.onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
}

private fun openAppSettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
}

private fun openNotificationSettings(context: Context) {
    runCatching {
        context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    }
}

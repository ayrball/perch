package com.perch.cam.ui

import android.app.KeyguardManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.PhoneRole
import com.perch.cam.data.ViewerMode
import com.perch.cam.util.PermissionHelper
import com.perch.cam.receiver.ResumeNotifier
import com.perch.cam.viewer.AlertAccess
import com.perch.cam.viewer.AlertStart
import com.perch.cam.viewer.ViewerAlertService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import com.perch.cam.service.RecordingService
import com.perch.cam.streaming.StreamState
import com.perch.cam.viewer.CameraEvent
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.CameraLinks
import com.perch.cam.viewer.CameraStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.map

internal sealed interface Page {
    object LocalDrive : Page
    object Settings : Page
    object ShowCode : Page
    object AddCamera : Page
    object OwnClips : Page
    object OwnMessages : Page
    object OwnRecordings : Page
    class CameraSettings(val access: AlertAccess, val revision: Long) : Page {
        // Even a signed-out pairing must remain removable.
        fun original(links: List<CameraLink>) = links.firstOrNull { it.access === access && it.current != null }
    }
    // Each opening owns one pairing. A late refusal can remove only that opening.
    sealed class OwnerPage(private val access: AlertAccess, val revision: Long) : Page {
        fun original(links: List<CameraLink>) = links.firstOrNull {
            it.access === access && it.hasOwnerCode() && it.client.ownerRevision.value == revision &&
                !it.state.value.deniesOwner(revision)
        }
    }
    class Messages(access: AlertAccess, revision: Long) : OwnerPage(access, revision)
    class Recordings(access: AlertAccess, revision: Long) : OwnerPage(access, revision)
    data class Live(val id: String) : Page
    data class Clip(val events: List<CameraEvent>, val event: CameraEvent, val access: Set<AlertAccess> = emptySet()) : Page
}

// Save destinations only. The viewer must unlock before the Drive page can read the account.
internal enum class SavedSettings {
    CAMERA, DRIVE, DRIVE_FROM_SETTINGS;

    fun restore(role: PhoneRole, driveConnected: Boolean, keyguardClear: Boolean): List<Page>? = when {
        this == CAMERA -> if (role == PhoneRole.CAMERA && keyguardClear) listOf(Page.Settings) else null
        role != PhoneRole.VIEWER || !driveConnected -> null
        this == DRIVE_FROM_SETTINGS -> listOf(Page.Settings, Page.LocalDrive)
        else -> listOf(Page.LocalDrive)
    }
}

internal fun List<Page>.savedSettings(role: PhoneRole): SavedSettings? = when {
    role == PhoneRole.CAMERA && lastOrNull() == Page.Settings -> SavedSettings.CAMERA
    role == PhoneRole.VIEWER && lastOrNull() == Page.LocalDrive ->
        if (getOrNull(lastIndex - 1) == Page.Settings) SavedSettings.DRIVE_FROM_SETTINGS else SavedSettings.DRIVE
    else -> null
}

sealed interface OpenRequest
object OpenSettings : OpenRequest

/** A notification replaces the stack so Back returns home, even without paired cameras. */
internal fun MutableList<Page>.openSettingsWarning(role: PhoneRole, driveConnected: Boolean) {
    val destination = when (role) {
        PhoneRole.CAMERA -> Page.Settings
        PhoneRole.VIEWER -> if (driveConnected) Page.LocalDrive else return
        PhoneRole.UNSET -> return
    }
    clear()
    add(destination)
}

/** Which camera a tapped alert is about. [day] shows what happened instead of the live picture. */
data class OpenCamera(val id: String, val day: Boolean, val timestamp: Long = 0L) : OpenRequest

/** What the screens need from the activity. */
class PhoneActions(
    val startCamera: () -> Unit,
    val stopCamera: () -> Unit,
    val allowCamera: () -> Unit
)

// Check again inside the effect in case onStop locks the viewer before the job runs.
@Composable
internal fun ViewerAlertStartEffect(
    settings: PerchSettings, plan: AlertStart, retry: Int, locked: () -> Boolean, start: () -> Unit
) {
    if (plan != AlertStart.READY || locked()) return
    LaunchedEffect(settings.role, settings.viewerAlerts, retry) {
        if (!locked()) start()
    }
}

@Composable
fun PerchUi(
    prefs: PerchPreferences,
    service: RecordingService?,
    stopped: Boolean,
    hasCamera: Boolean,
    request: OpenRequest?,
    alertRetry: Int,
    onOpened: () -> Unit,
    appScope: CoroutineScope,
    actions: PhoneActions
) {
    val context = LocalContext.current
    val currentSettings by prefs.settingsFlow.collectAsState()
    val role = currentSettings.role
    val pages = rememberSaveable(role, saver = Saver<SnapshotStateList<Page>, SavedSettings>(
        save = { it.savedSettings(role) },
        restore = { saved ->
            // Hands-free camera starts can appear over the lock screen.
            val keyguardClear = role == PhoneRole.CAMERA &&
                context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
            saved.restore(role, currentSettings.googleDriveConnected, keyguardClear)?.let {
                mutableStateListOf<Page>().apply { addAll(it) }
            }
        }
    )) { mutableStateListOf<Page>() }
    // Keep the consent launcher's registration key while the viewer hides the page on lock.
    val driveState = if (pages.lastOrNull() == Page.LocalDrive) rememberSaveableStateHolder() else null
    val viewer = LocalViewer.current
    if (role == PhoneRole.VIEWER && viewer.lockEnabled) {
        SecureViewer()
        if (!viewer.unlocked) {
            ViewerLocked()
            return
        }
    }
    val store = remember { CameraStore.get(context) }
    if (role == PhoneRole.VIEWER) {
        val ready = remember(store) { mutableStateOf(store.alertIds.complete) }
        LaunchedEffect(store) { viewer.warnIfCleanupPending() }
        WhileVisible(store, alertRetry) {
            // onStop can lock the session before Compose removes this effect.
            if (viewer.lockEnabled && !viewer.unlocked) return@WhileVisible
            store.retryIfIncomplete()
            ready.value = true
            if (!store.alertIds.complete) viewer.warnAboutCameraList()
        }
        // Subscribe after the first attempt so navigation never starts with a stale empty list.
        if (!ready.value) return
    }
    val snapshot by store.snapshots.collectAsState()
    val cameras = snapshot.cameras
    // The camera list can look identical after a rapid replacement or removal and re-add.
    val links = remember(snapshot, viewer.order) {
        val byId = CameraLinks.get(context).forCameras().associateBy { it.id }
        cameraOrder(viewer.order, byId.keys.toList()).map { byId.getValue(it) }
    }
    val back: () -> Unit = { pages.removeLastOrNull() }
    fun openCameraSettings(link: CameraLink) {
        val access = link.access ?: return
        if (link.current != null) pages.add(Page.CameraSettings(access, link.client.ownerRevision.value))
    }
    BackHandler(pages.isNotEmpty()) { back() }

    // Keep an unavailable target pending across failed attempts and later foreground entries.
    val openCamera = (request as? OpenCamera)?.takeIf { target ->
        snapshot.alerts.complete || cameras.any { it.id == target.id }
    }
    LaunchedEffect(request, role, openCamera) {
        if (request == OpenSettings) {
            pages.openSettingsWarning(role, currentSettings.googleDriveConnected)
            onOpened()
            return@LaunchedEffect
        }
        if (openCamera == null || role != PhoneRole.VIEWER) return@LaunchedEffect
        pages.clear()
        if (openCamera.day) {
            prefs.updateSettings { it.copy(viewerMode = ViewerMode.DAY) }
            // DayView consumes the request once it appears. With no cameras it cannot appear.
            if (links.isEmpty()) onOpened()
        } else {
            pages.add(Page.Live(openCamera.id))
            onOpened()
        }
    }

    val alerts = currentSettings.viewerAlerts
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val alertStart = AlertStart.decide(currentSettings) { snapshot }
    LaunchedEffect(role, alertStart, alerts) {
        // The viewer already warns about a failed read. Do not repost on tap.
        if (alertStart == AlertStart.IDLE) ResumeNotifier.cancelViewer(context)
        if (alertStart == AlertStart.READY && !PermissionHelper.hasNotificationPermission(context)) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    ViewerAlertStartEffect(currentSettings, alertStart, alertRetry, { viewer.lockEnabled && !viewer.unlocked }) {
        ViewerAlertService.startIfWanted(context)
    }

    val becomeCamera = {
        viewer.lock()
        prefs.becomeCamera(Build.MODEL ?: "Camera")
        actions.startCamera()
    }

    when (role) {
        PhoneRole.UNSET -> WelcomeScreen(
            onCamera = becomeCamera,
            onViewer = { prefs.updateSettings { it.copy(role = PhoneRole.VIEWER) } }
        )

        PhoneRole.CAMERA -> {
            val own = ownLink(prefs)
            val recordingsAvailable = service != null && !stopped
            when (val page = pages.lastOrNull()) {
                Page.Settings -> CameraSettingsScreen(
                    prefs, service?.cameraEngine?.engineState?.collectAsState()?.value?.streamState ?: StreamState.IDLE,
                    supported = service?.cameraEngine?.engineState?.collectAsState()?.value?.supportedQualities.orEmpty().map { it.label },
                    onMicrophone = { service?.onMicrophoneAllowed() },
                    onMessages = { pages.add(Page.OwnMessages) },
                    onBecomeViewer = {
                        actions.stopCamera()
                        prefs.updateSettings { it.copy(role = PhoneRole.VIEWER, controlServerEnabled = false) }
                    },
                    onBack = back
                )
                Page.ShowCode -> ShowCodeScreen(prefs, back)
                Page.OwnMessages -> MessagesScreen(own, back)
                Page.OwnClips -> Screen {
                    TopBar("Clips", back) {
                        QuietButton("Recordings", enabled = recordingsAvailable) { pages.add(Page.OwnRecordings) }
                    }
                    DayView(listOf(own), live = false) { all, e -> pages.add(Page.Clip(all, e)) }
                }
                Page.OwnRecordings -> if (recordingsAvailable) {
                    RecordingsScreen(own, appScope, back)
                } else Screen {
                    TopBar("Recordings", back)
                    Note("Start the camera to see recordings.", Modifier.padding(16.dp))
                }
                is Page.Clip -> ClipScreen(listOf(own), page.events, page.event, appScope, back)
                else -> CameraPhoneScreen(
                    prefs, service, stopped, hasCamera,
                    onStart = actions.startCamera, onStop = actions.stopCamera, onAllowCamera = actions.allowCamera,
                    // A phone set up before pairing existed gets its id and code here.
                    onAddViewer = { prefs.becomeCamera(Build.MODEL ?: "Camera"); pages.add(Page.ShowCode) },
                    onClips = { prefs.becomeCamera(Build.MODEL ?: "Camera"); pages.add(Page.OwnClips) },
                    onSettings = { pages.add(Page.Settings) }
                )
            }
        }

        PhoneRole.VIEWER -> when (val page = pages.lastOrNull()) {
            Page.LocalDrive -> if (currentSettings.googleDriveConnected) {
                driveState!!.SaveableStateProvider("drive") { LocalDriveScreen(prefs, currentSettings, back) }
            } else LaunchedEffect(page) { back() }
            Page.Settings -> ViewerSettingsScreen(
                prefs, links, ::openCameraSettings, { pages.add(Page.AddCamera) },
                { pages.add(Page.LocalDrive) }, becomeCamera, back
            )
            Page.AddCamera -> AddCameraScreen({
                when (store.add(it)) {
                    CameraStore.Addition.ADDED -> back()
                    CameraStore.Addition.BLOCKED -> viewer.warnAboutCameraList()
                    CameraStore.Addition.ALERTS_PENDING -> viewer.warnReplacementBlocked()
                }
            }, back)
            is Page.CameraSettings -> key(page) {
                val link = page.original(links)
                if (link == null) {
                    SideEffect { pages.remove(page) }
                } else {
                    RemoteSettingsScreen(
                        link, page.revision,
                        onMessages = {
                            if (pages.lastOrNull() === page) pages.add(Page.Messages(page.access, page.revision))
                        },
                        onRecordings = {
                            if (pages.lastOrNull() === page) pages.add(Page.Recordings(page.access, page.revision))
                        },
                        onRemove = {
                            if (pages.lastOrNull() === page) when (store.remove(page.access)) {
                                CameraStore.Removal.BLOCKED -> viewer.warnAboutCameraList()
                                CameraStore.Removal.REMOVED -> pages.remove(page)
                                CameraStore.Removal.ALERTS_PENDING -> viewer.warnRemovalBlocked()
                            }
                        }, onBack = { pages.remove(page) }
                    )
                }
            }
            is Page.OwnerPage -> key(page) {
                val link = page.original(links)
                if (link == null || link.client.ownerRevision.collectAsState().value != page.revision) {
                    SideEffect { pages.remove(page) }
                } else if (page is Page.Recordings) {
                    RemoteRecordingsScreen(link, appScope) { pages.remove(page) }
                } else {
                    MessagesScreen(link) { pages.remove(page) }
                }
            }
            is Page.Live -> links.firstOrNull { it.id == page.id }?.let { link ->
                LiveScreen(link, { if (pages.lastOrNull() === page) openCameraSettings(link) }, back)
            } ?: LaunchedEffect(page) { back() }
            is Page.Clip -> {
                // An old event must never start playback through a replacement link with the same ID.
                val original = links.filter { it.access != null && it.access in page.access }
                ClipScreen(original, page.events, page.event, appScope, back)
            }
            else -> if (links.isEmpty()) NoCameras(
                onAdd = { pages.add(Page.AddCamera) },
                onDrive = if (currentSettings.googleDriveConnected) ({ pages.add(Page.LocalDrive) }) else null
            ) {
                viewer.lock()
                prefs.updateSettings { it.copy(role = PhoneRole.UNSET) }
            } else ViewerHome(prefs, links, openCamera?.takeIf { it.day }, onOpened, pages::add)
        }
    }
}

@Composable
private fun ownLink(prefs: PerchPreferences): CameraLink {
    val s by prefs.settingsFlow.collectAsState()
    val scope = rememberCoroutineScope()
    return remember(s.cameraId, s.cameraName, s.controlPort, s.controlToken) {
        CameraLinks.toThisPhone(s.cameraId, s.cameraName, s.controlPort, s.controlToken, scope)
    }
}

@Composable
private fun ViewerHome(
    prefs: PerchPreferences,
    links: List<CameraLink>,
    dayRequest: OpenCamera?,
    onDayOpened: () -> Unit,
    open: (Page) -> Unit
) {
    val s by prefs.settingsFlow.collectAsState()
    val full = monitorFullscreen(s.viewerMode == ViewerMode.WALL)
    Screen(video = s.viewerMode == ViewerMode.WALL) {
        when (s.viewerMode) {
            ViewerMode.WALL -> MonitorBox(full) { Wall(links) { open(Page.Live(it.id)) } }
            ViewerMode.DAY -> DayView(
                links, live = true, onLive = { open(Page.Live(it.id)) },
                dayRequest = dayRequest, onDayOpened = onDayOpened
            ) { all, e -> open(Page.Clip(all, e, links.mapNotNull { it.access }.toSet())) }
        }
        if (!full.active) ModeBar(s.viewerMode, { m -> prefs.updateSettings { it.copy(viewerMode = m) } }, { open(Page.Settings) })
    }
}

@Composable
private fun NoCameras(onAdd: () -> Unit, onDrive: (() -> Unit)?, onBack: () -> Unit) = Screen {
    BackHandler(onBack = onBack)
    TopBar("", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
        Text("Add your first camera", fontSize = 28.sp, fontWeight = FontWeight.Medium)
        Text(
            "Set up Perch on the phone that will be the camera. Then add it here with its code.",
            Modifier.padding(top = 12.dp, bottom = 24.dp), color = palette.muted, fontSize = 16.sp, lineHeight = 23.sp
        )
        MainButton("Add a camera", onClick = onAdd)
        if (onDrive != null) QuietButton("Drive on this phone", Modifier.padding(top = 12.dp), onClick = onDrive)
    }
}

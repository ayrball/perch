package com.perch.cam.ui

import android.app.KeyguardManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PhoneRole
import com.perch.cam.data.ViewerAlerts
import com.perch.cam.data.ViewerMode
import com.perch.cam.util.PermissionHelper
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

private sealed interface Page {
    object Settings : Page
    object ShowCode : Page
    object AddCamera : Page
    object OwnClips : Page
    data class Recordings(val id: String) : Page
    data class CameraSettings(val id: String) : Page
    data class Messages(val id: String) : Page
    data class Live(val id: String) : Page
    data class Clip(val events: List<CameraEvent>, val event: CameraEvent) : Page
}

/** Which camera a tapped alert is about. [day] shows what happened instead of the live picture. */
data class OpenCamera(val id: String, val day: Boolean, val timestamp: Long = 0L)

/** What the screens need from the activity. */
class PhoneActions(
    val startCamera: () -> Unit,
    val stopCamera: () -> Unit,
    val allowCamera: () -> Unit
)

@Composable
fun PerchUi(
    prefs: PerchPreferences,
    service: RecordingService?,
    stopped: Boolean,
    hasCamera: Boolean,
    openSettings: Boolean,
    onSettingsOpened: () -> Unit,
    openCamera: OpenCamera?,
    onCameraOpened: () -> Unit,
    appScope: CoroutineScope,
    actions: PhoneActions
) {
    val context = LocalContext.current
    val currentSettings by prefs.settingsFlow.collectAsState()
    val role = currentSettings.role
    // Save only whether camera settings is on top. Hands-free starts can appear over the lock screen.
    val pages = rememberSaveable(role, saver = Saver<SnapshotStateList<Page>, Boolean>(
        save = { role == PhoneRole.CAMERA && it.lastOrNull() == Page.Settings },
        restore = { settings ->
            if (settings && role == PhoneRole.CAMERA &&
                context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
            ) mutableStateListOf<Page>(Page.Settings) else null
        }
    )) { mutableStateListOf<Page>() }
    val viewer = LocalViewer.current
    if (role == PhoneRole.VIEWER && viewer.lockEnabled) {
        SecureViewer()
        if (!viewer.unlocked) {
            ViewerLocked()
            return
        }
    }
    val store = remember { CameraStore.get(context) }
    val cameras by store.cameras.collectAsState()
    // Names and addresses change; the links themselves stay while the set of cameras is the same.
    val links = remember(cameras.map { it.id }, viewer.order) {
        val byId = CameraLinks.get(context).forCameras(cameras).associateBy { it.id }
        cameraOrder(viewer.order, cameras.map { it.id }).map { byId.getValue(it) }
    }
    val back: () -> Unit = { pages.removeLastOrNull() }
    BackHandler(pages.isNotEmpty()) { back() }

    LaunchedEffect(openSettings, role) {
        if (openSettings && role == PhoneRole.CAMERA) {
            pages.clear()
            pages.add(Page.Settings)
            onSettingsOpened()
        }
    }

    LaunchedEffect(openCamera, role) {
        if (openCamera == null || role != PhoneRole.VIEWER) return@LaunchedEffect
        pages.clear()
        if (openCamera.day) {
            prefs.updateSettings { it.copy(viewerMode = ViewerMode.DAY) }
            // DayView consumes the request once it appears. With no cameras it cannot appear.
            if (links.isEmpty()) onCameraOpened()
        } else {
            pages.add(Page.Live(openCamera.id))
            onCameraOpened()
        }
    }

    val alerts = currentSettings.viewerAlerts
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(role, cameras.isEmpty(), alerts) {
        if (role != PhoneRole.VIEWER || cameras.isEmpty() || alerts == ViewerAlerts.OFF) return@LaunchedEffect
        if (!PermissionHelper.hasNotificationPermission(context)) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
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
                    onMessages = { pages.add(Page.Messages(own.id)) },
                    onBecomeViewer = {
                        actions.stopCamera()
                        prefs.updateSettings { it.copy(role = PhoneRole.VIEWER, controlServerEnabled = false) }
                    },
                    onBack = back
                )
                Page.ShowCode -> ShowCodeScreen(prefs, back)
                is Page.Messages -> MessagesScreen(own, back)
                Page.OwnClips -> Screen {
                    TopBar("Clips", back) {
                        QuietButton("Recordings", enabled = recordingsAvailable) { pages.add(Page.Recordings(own.id)) }
                    }
                    DayView(listOf(own), live = false) { all, e -> pages.add(Page.Clip(all, e)) }
                }
                is Page.Recordings -> if (recordingsAvailable) {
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
            Page.Settings -> ViewerSettingsScreen(
                prefs, links, { pages.add(Page.CameraSettings(it.id)) }, { pages.add(Page.AddCamera) }, becomeCamera, back
            )
            Page.AddCamera -> AddCameraScreen({ store.add(it); back() }, back)
            is Page.CameraSettings -> links.firstOrNull { it.id == page.id }
                ?.let {
                    RemoteSettingsScreen(
                        it, onMessages = { pages.add(Page.Messages(page.id)) },
                        onRecordings = { pages.add(Page.Recordings(page.id)) },
                        onRemove = { back(); store.remove(page.id) }, onBack = back
                    )
                }
                ?: LaunchedEffect(page) { back() }
            is Page.Recordings -> links.firstOrNull { it.id == page.id }
                ?.let { RemoteRecordingsScreen(it, appScope, back) }
                ?: LaunchedEffect(page) { back() }
            is Page.Messages -> links.firstOrNull { it.id == page.id }?.let { MessagesScreen(it, back) } ?: LaunchedEffect(page) { back() }
            is Page.Live -> links.firstOrNull { it.id == page.id }?.let { LiveScreen(it, { pages.add(Page.CameraSettings(page.id)) }, back) } ?: LaunchedEffect(page) { back() }
            is Page.Clip -> ClipScreen(links, page.events, page.event, appScope, back)
            else -> if (links.isEmpty()) NoCameras({ pages.add(Page.AddCamera) }) {
                viewer.lock()
                prefs.updateSettings { it.copy(role = PhoneRole.UNSET) }
            } else ViewerHome(prefs, links, openCamera?.takeIf { it.day }, onCameraOpened, pages::add)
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
            ) { all, e -> open(Page.Clip(all, e)) }
        }
        if (!full.active) ModeBar(s.viewerMode, { m -> prefs.updateSettings { it.copy(viewerMode = m) } }, { open(Page.Settings) })
    }
}

@Composable
private fun NoCameras(onAdd: () -> Unit, onBack: () -> Unit) = Screen {
    BackHandler(onBack = onBack)
    TopBar("", onBack)
    Column(Modifier.weight(1f).padding(horizontal = 20.dp)) {
        Text("Add your first camera", fontSize = 28.sp, fontWeight = FontWeight.Medium)
        Text(
            "Set up Perch on the phone that will be the camera. Then add it here with its code.",
            Modifier.padding(top = 12.dp, bottom = 24.dp), color = palette.muted, fontSize = 16.sp, lineHeight = 23.sp
        )
        MainButton("Add a camera", onClick = onAdd)
    }
}

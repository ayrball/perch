package com.perch.cam.ui

import android.Manifest
import android.content.res.Configuration
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Message
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.outlined.FlashlightOff
import androidx.compose.material.icons.outlined.FlashlightOn
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.perch.cam.camera.NightMode
import com.perch.cam.control.RemoteSettings
import com.perch.cam.detection.ObjectKind
import com.perch.cam.util.PermissionHelper
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.CameraStatus
import com.perch.cam.viewer.LinkState
import com.perch.cam.viewer.viewerErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/** The status is a few seconds old, so [shown] is what was just asked for until the camera has caught up. */
private class Asked<T : Any> {
    var wish by mutableStateOf<T?>(null)
    fun shown(real: T): T = wish ?: real
}

@Composable
private fun <T : Any> rememberAsked(link: CameraLink): Asked<T> {
    val asked = remember(link) { Asked<T>() }
    LaunchedEffect(asked.wish) {
        if (asked.wish != null) { delay(4_500); asked.wish = null }
    }
    return asked
}

/** Sends at most 5 changes a second while a finger moves, and always the last one. */
@Composable
private fun <T : Any> rememberSteady(link: CameraLink, send: suspend (T) -> Unit): Channel<T> {
    val latest by rememberUpdatedState(send)
    val channel = remember(link) { Channel<T>(Channel.CONFLATED) }
    LaunchedEffect(channel) { for (v in channel) { latest(v); delay(200) } }
    return channel
}

internal fun liveStatusLabel(s: CameraStatus): String {
    if (!s.recordingGap || s.access != "owner") {
        return listOf(now(s), s.quality).filter(String::isNotEmpty).joinToString(", ")
    }
    return listOfNotNull(
        "Siren".takeIf { s.siren },
        now(s).takeIf { s.hasLivePerson || s.motion },
        "Not recording"
    ).joinToString(" · ")
}

internal fun recordingAction(paused: Boolean, requestedPause: Boolean?): String = when {
    requestedPause == true && !paused -> "Pause requested"
    requestedPause == false && paused -> "Resume requested"
    paused -> "Paused. Resume"
    else -> "Pause"
}

internal enum class LiveSheet { Say, More }

internal fun retainedLiveSheet(open: LiveSheet?, state: LinkState): LiveSheet? = when (state) {
    is LinkState.Online -> open.takeIf { state.status.access == "owner" }
    LinkState.Unreachable, LinkState.Connecting -> open.takeIf { it == LiveSheet.Say }
    LinkState.SignedOut -> null
}

/** One camera with everything that can be done from here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveScreen(link: CameraLink, onSettings: () -> Unit, onBack: () -> Unit) = Screen(video = true) {
    KeepScreenOn()
    val context = LocalContext.current
    val state by link.state.whileVisible()
    val status = (state as? LinkState.Online)?.status
    val scope = rememberCoroutineScope()
    val owner = status?.access == "owner"
    val sound = if (owner) rememberLiveSound(link) else remember { LiveSound() }
    var message by remember(link) { mutableStateOf<String?>(null) }
    // Only online owner buttons open a sheet. Never restore it for a new pairing.
    var sheet by remember(link) { mutableStateOf<LiveSheet?>(null) }
    val visibleSheet = retainedLiveSheet(sheet, state)
    if (sheet != visibleSheet) SideEffect { sheet = null }
    var showBoxes by rememberSaveable(link) { mutableStateOf(false) }
    val light = rememberAsked<Boolean>(link)
    val zoom = rememberAsked<Float>(link)

    suspend fun attempt(undo: () -> Unit = {}, action: suspend () -> Unit) {
        try {
            action()
            message = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            undo()
            message = viewerErrorMessage(e)
        }
    }
    LaunchedEffect(message) { if (message != null) { delay(5_000); message = null } }
    val send: (() -> Unit, suspend () -> Unit) -> Unit = { undo, action -> scope.launch { attempt(undo, action) } }

    val zooms = rememberSteady<Float>(link) { z -> attempt({ zoom.wish = null }) { link.client.setZoom(z) } }
    val setZoom: (Float) -> Unit = { z ->
        if (status != null) {
            val within = z.coerceIn(status.minZoom, status.maxZoom)
            zoom.wish = within
            zooms.trySend(within)
        }
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        message = if (ok) "Now hold the button and talk." else "Allow the microphone for Perch in Android's settings to talk."
    }

    val viewer = LocalViewer.current
    val full = monitorFullscreen(true)
    val pip = viewer.inPip
    // A hands-free conversation must stop when rotation hides its stop button.
    LaunchedEffect(full.active, pip, sound) {
        if (full.active || pip) sound.talk(false)
        if (pip) sound.listen(false)
    }
    val picture: @Composable (Modifier) -> Unit = { m ->
        Box(m, contentAlignment = Alignment.Center) {
            LiveView(link, state, Modifier.matchParentSize(), fill = false) {
                if (owner && status != null && !pip) {
                    if (showBoxes) ObjectBoxes(status)
                    PictureTouch(zoom.shown(status.zoom), setZoom) { x, y -> send({}) { link.client.focusAt(x, y) } }
                }
            }
            if (!pip) {
                val floatVideo: (() -> Unit)? = if (viewer.supportsPip && viewer.allowPip) {
                    {
                        sound.talk(false)
                        sound.listen(false)
                        viewer.enterPip()
                    }
                } else null
                MonitorControls(full, floatVideo)
            }
            if (owner && !pip && !full.active && status != null && status.maxZoom > status.minZoom + 0.1f) {
                ZoomChips(status, zoom.shown(status.zoom), Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp), setZoom)
            }
        }
    }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val line: @Composable () -> Unit = {
        val person = status?.hasLivePerson == true
        val gap = owner && status?.recordingGap == true
        val special = message ?: sound.problem ?: when {
            sound.isTalking && sound.isConnected -> "Talking to ${link.name}"
            sound.isTalking || (sound.isListening && !sound.isConnected) -> "Connecting the sound"
            status?.speaking == true -> "${link.name} is speaking"
            else -> null
        }
        Text(
            special ?: status?.let(::liveStatusLabel).orEmpty(),
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (landscape) 6.dp else 12.dp),
            color = when {
                special != null -> palette.muted
                person -> palette.accent
                gap -> palette.danger
                else -> palette.muted
            }, fontSize = 15.sp
        )
    }
    val lightOn = light.shown(status?.flashlight == true)
    val buttons: List<@Composable () -> Unit> = listOf(
        {
            RoundButton(if (lightOn) Icons.Outlined.FlashlightOn else Icons.Outlined.FlashlightOff, "Light", on = lightOn, enabled = status?.hasLight == true) {
                light.wish = !lightOn
                send({ light.wish = null }) { link.client.flashlight(!lightOn) }
            }
        },
        {
            RoundButton(
                if (sound.isListening) Icons.AutoMirrored.Outlined.VolumeUp else Icons.AutoMirrored.Outlined.VolumeOff, "Listen",
                on = sound.isListening, enabled = status != null
            ) {
                if (!sound.isListening && status?.canHear == false) message = "Sound is off. Allow the microphone on ${link.name}, then turn on Viewers can listen."
                else sound.listen(!sound.isListening)
            }
        },
        {
            TalkButton(sound.isTalking, status != null, if (landscape) 60.dp else 80.dp) { on ->
                if (!on) sound.talk(false)
                else if (PermissionHelper.hasAudioPermission(context)) {
                    // A talk with somebody goes both ways.
                    if (status?.canHear == true) sound.listen(true)
                    sound.talk(true)
                } else microphone.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        { RoundButton(Icons.AutoMirrored.Outlined.Message, "Say", enabled = status != null) { sheet = LiveSheet.Say } },
        { RoundButton(Icons.Outlined.Tune, "More", enabled = status != null) { sheet = LiveSheet.More } }
    )

    if (landscape || pip) {
        Row(Modifier.weight(1f)) {
            picture(Modifier.weight(1f).fillMaxHeight())
            if (!full.active && !pip) Column(Modifier.width(196.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
                TopBar(link.name, onBack)
                line()
                if (owner) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) { buttons[0](); buttons[1]() }
                if (owner) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) { buttons[2]() }
                if (owner) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) { buttons[3](); buttons[4]() }
            }
        }
    } else {
        TopBar(link.name, onBack)
        picture(Modifier.weight(1f).fillMaxWidth())
        line()
        if (owner) Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically
        ) { buttons.forEach { it() } }
    }

    if (!pip && visibleSheet != null) ModalBottomSheet(
        onDismissRequest = { sheet = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color(0xFF181A19), contentColor = palette.ink
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            if (visibleSheet == LiveSheet.Say) {
                Text("Say something", Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                if (!owner) Note("Camera offline. Wait for it to reconnect before sending or saving.", Modifier.padding(horizontal = 16.dp))
                MessagesPanel(link)
            } else if (owner && status != null) {
                MorePanel(link, status, showBoxes, { showBoxes = it }, zoom.shown(status.zoom), setZoom, ::attempt, { sheet = null; onSettings() })
                message?.let { Note(it, Modifier.padding(16.dp), danger = true) }
            }
        }
    }
}

/** Hold it like a walkie-talkie, or tap it once to talk with free hands and again to stop. */
@Composable
private fun TalkButton(talking: Boolean, enabled: Boolean, size: Dp, onTalk: (Boolean) -> Unit) {
    val isTalking by rememberUpdatedState(talking)
    val talk by rememberUpdatedState(onTalk)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.padding(4.dp).size(size).clip(CircleShape)
                .background(if (!enabled) palette.quiet else if (talking) Color(0xFFFF5A4F) else palette.accent)
                .semantics {
                    role = Role.Button
                    contentDescription = "Talk"
                    stateDescription = if (talking) "On" else "Off"
                    onClick { talk(!isTalking); true }
                }
                .then(if (!enabled) Modifier else Modifier.pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown().consume()
                        val wasOn = isTalking
                        val start = System.nanoTime()
                        if (!wasOn) talk(true)
                        waitForUpOrCancellation()
                        val held = (System.nanoTime() - start) / 1_000_000 > TAP_MS
                        if (wasOn || held) talk(false)
                    }
                }),
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Filled.Mic, null, Modifier.size(34.dp), tint = if (!enabled) palette.muted else if (talking) Color.White else palette.onAccent) }
        Text(if (talking) "Talking" else "Talk", fontSize = 13.sp, color = if (enabled) palette.ink else palette.muted)
    }
}

private const val TAP_MS = 350

@Composable
private fun ZoomChips(status: CameraStatus, zoom: Float, modifier: Modifier, onZoom: (Float) -> Unit) {
    val steps = listOf(status.minZoom, 1f, 2f, 5f).filter { it in status.minZoom..status.maxZoom }.distinct().sorted()
    val nearest = steps.lastOrNull { zoom >= it - 0.05f } ?: steps.first()
    Row(modifier.clip(CircleShape).background(Color(0x99000000)).padding(4.dp)) {
        steps.forEach { step ->
            val on = step == nearest
            Box(
                Modifier.size(44.dp).clip(CircleShape).background(if (on) Color(0xE6FFFFFF) else Color.Transparent)
                    .selectable(on, role = Role.RadioButton) { onZoom(step) },
                contentAlignment = Alignment.Center
            ) { Text(zoomText(if (on) zoom else step), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (on) Color.Black else Color.White) }
        }
    }
}

private fun zoomText(z: Float): String =
    (if (z % 1f < 0.05f || z % 1f > 0.95f) "${z.roundToInt()}" else "%.1f".format(Locale.US, z)) + "×"

/** Two fingers zoom, a tap sets the focus there, a double tap goes back to normal. */
@Composable
private fun BoxScope.PictureTouch(zoom: Float, onZoom: (Float) -> Unit, onFocus: (Float, Float) -> Unit) {
    val current by rememberUpdatedState(zoom)
    val zoomTo by rememberUpdatedState(onZoom)
    val focus by rememberUpdatedState(onFocus)
    var ring by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(ring) { if (ring != null) { delay(1_200); ring = null } }
    Canvas(
        Modifier.matchParentSize()
            .pointerInput(Unit) { detectTransformGestures { _, _, factor, _ -> if (factor != 1f) zoomTo(current * factor) } }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { zoomTo(if (current > 1.05f) 1f else 2f) },
                    onTap = { at -> ring = at; focus((at.x / size.width).coerceIn(0f, 1f), (at.y / size.height).coerceIn(0f, 1f)) }
                )
            }
    ) { ring?.let { drawCircle(Color(0xFFFFD02E), 32.dp.toPx(), it, style = Stroke(2.dp.toPx())) } }
}

@Composable
private fun BoxScope.ObjectBoxes(status: CameraStatus) = Canvas(Modifier.matchParentSize()) {
    status.liveObjects.forEach { (kind, box) ->
        drawRoundRect(
            if (kind == ObjectKind.PERSON) Color(0xFFFFD02E) else Color.White,
            Offset(box.x * size.width, box.y * size.height), Size(box.w * size.width, box.h * size.height),
            CornerRadius(8.dp.toPx()), Stroke(2.dp.toPx())
        )
    }
}

/** The controls that are not needed every day. */
@Composable
private fun MorePanel(
    link: CameraLink, status: CameraStatus, showBoxes: Boolean, onShowBoxes: (Boolean) -> Unit, zoom: Float, onZoom: (Float) -> Unit,
    attempt: suspend (undo: () -> Unit, action: suspend () -> Unit) -> Unit, onSettings: () -> Unit
) {
    val scope: CoroutineScope = rememberCoroutineScope()
    var askSiren by remember { mutableStateOf(false) }
    var askRestart by remember { mutableStateOf(false) }
    val siren = rememberAsked<Boolean>(link)
    val paused = rememberAsked<Boolean>(link)
    val exposure = rememberAsked<Int>(link)
    val exposures = rememberSteady<Int>(link) { v -> attempt({ exposure.wish = null }) { link.client.setExposure(v) } }
    var settings by remember(link) { mutableStateOf<RemoteSettings?>(null) }
    LaunchedEffect(link) { attempt({}) { settings = link.client.settings() } }

    if (status.maxZoom > status.minZoom + 0.1f) SliderRow("Zoom", zoom, status.minZoom..status.maxZoom, zoomText(zoom)) { onZoom(it) }
    if (status.maxExposure > status.minExposure) {
        val value = exposure.shown(status.exposure)
        SliderRow("Brightness", value.toFloat(), status.minExposure.toFloat()..status.maxExposure.toFloat(), if (value > 0) "+$value" else "$value") {
            val steps = it.roundToInt()
            if (steps != value) { exposure.wish = steps; exposures.trySend(steps) }
        }
    }
    settings?.let { s ->
        Text("Night view", Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp), fontSize = 16.sp)
        Segments(listOf(NightMode.AUTO to "Auto", NightMode.ON to "On", NightMode.OFF to "Off"), s.values.nightMode, Modifier.padding(horizontal = 16.dp)) { mode ->
            scope.launch {
                settings = s.copy(values = s.values.copy(nightMode = mode))
                attempt({ settings = s }) { settings = link.client.changeSettings(mapOf("nightMode" to mode.name)) }
            }
        }
    }
    SwitchRow("Mark people, pets and vehicles", showBoxes, onChange = onShowBoxes)
    Line()
    val sirenOn = siren.shown(status.siren)
    ValueRow("Siren", if (sirenOn) "Stop it" else "Sound it") {
        if (!sirenOn) askSiren = true else {
            siren.wish = false
            scope.launch { attempt({ siren.wish = null }) { link.client.siren(false) } }
        }
    }
    Line()
    ValueRow("Front or back camera", "Switch") { scope.launch { attempt({}) { link.client.flipCamera() } } }
    Line()
    LaunchedEffect(status.paused) {
        if (paused.wish == status.paused) paused.wish = null
    }
    ValueRow("Recording", recordingAction(status.paused, paused.wish),
        enabled = paused.shown(status.paused) == status.paused) {
        paused.wish = !status.paused
        scope.launch { attempt({ paused.wish = null }) { link.client.setRecording(status.paused) } }
    }
    Line()
    ValueRow("Camera", "Restart") { askRestart = true }
    Line()
    ValueRow("All settings", "Open", onClick = onSettings)

    if (askSiren) Confirm(
        "Sound the siren?", "${link.name} makes a loud alarm sound for 10 seconds, or until you stop it.", "Sound siren", { askSiren = false }
    ) {
        siren.wish = true
        scope.launch { attempt({ siren.wish = null }) { link.client.siren(true) } }
    }
    if (askRestart) Confirm(
        "Restart the camera?", "The picture goes away for a few seconds. This helps when the picture is stuck.", "Restart", { askRestart = false }
    ) { scope.launch { attempt({}) { link.client.restartCamera() } } }
}

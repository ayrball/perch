package com.perch.cam.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.FlashlightOff
import androidx.compose.material.icons.outlined.FlashlightOn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.CameraStatus
import com.perch.cam.viewer.LinkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Every camera at once, edge to edge. */
@Composable
fun ColumnScope.Wall(links: List<CameraLink>, onOpen: (CameraLink) -> Unit) {
    KeepScreenOn()
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val columns = when {
        landscape -> if (links.size == 1) 1 else if (links.size <= 4) 2 else 3
        else -> if (links.size <= 4) 1 else 2
    }
    val rows = links.chunked(columns)
    val fits = rows.size <= 4
    Column(
        Modifier.weight(1f).fillMaxWidth().then(if (fits) Modifier else Modifier.verticalScroll(rememberScrollState())),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        rows.forEach { row ->
            Row(
                if (fits) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                row.forEach { link ->
                    Tile(link, Modifier.weight(1f).then(if (fits) Modifier.fillMaxHeight() else Modifier.aspectRatio(16f / 9f))) { onOpen(link) }
                }
                repeat(columns - row.size) { if (rows.size > 1) Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun Tile(link: CameraLink, modifier: Modifier, onClick: () -> Unit) {
    val state by link.state.whileVisible()
    val status = (state as? LinkState.Online)?.status
    val person = (status?.people ?: 0) > 0
    Box(modifier.clickable(onClickLabel = "Open ${link.name}", onClick = onClick)) {
        LiveView(link, state, Modifier.fillMaxSize())
        if (person) Box(Modifier.fillMaxSize().border(3.dp, palette.accent))
        Text(
            link.name + when {
                person -> ", person now"
                status?.motion == true -> ", motion now"
                else -> ""
            },
            Modifier.align(Alignment.BottomStart).background(if (person) palette.accent else palette.background)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            fontSize = 14.sp, fontWeight = FontWeight.Medium, color = if (person) palette.onAccent else Color.White
        )
    }
}

/** One camera, all of its picture, with its controls. */
@Composable
fun LiveScreen(link: CameraLink, onBack: () -> Unit) = Screen(video = true) {
    KeepScreenOn()
    val state by link.state.whileVisible()
    val status = (state as? LinkState.Online)?.status
    val scope = rememberCoroutineScope()
    var askSiren by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    // The status is a few seconds old, so show what was just asked for until it catches up.
    var light by remember(status?.flashlight) { mutableStateOf(status?.flashlight == true) }
    var siren by remember(status?.siren) { mutableStateOf(status?.siren == true) }

    fun send(undo: () -> Unit = {}, action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
                message = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                undo()
                message = "${link.name} did not do that. ${e.message.orEmpty()}"
                delay(4_000)
                message = null
            }
        }
    }

    TopBar(link.name, onBack)
    LiveView(link, state, Modifier.weight(1f).fillMaxWidth(), fill = false)
    Text(message ?: describe(status), Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), color = palette.muted, fontSize = 14.sp)
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        IconButton(enabled = status != null, onClick = {
            val on = !light
            light = on
            send({ light = !on }) { link.client.flashlight(on) }
        }) {
            Icon(
                if (light) Icons.Outlined.FlashlightOn else Icons.Outlined.FlashlightOff,
                if (light) "Turn flashlight off" else "Turn flashlight on", tint = if (light) palette.accent else palette.ink
            )
        }
        IconButton(enabled = status != null, onClick = {
            if (siren) { siren = false; send({ siren = true }) { link.client.siren(false) } } else askSiren = true
        }) {
            Icon(Icons.Outlined.Campaign, if (siren) "Stop siren" else "Sound siren", tint = if (siren) palette.accent else palette.ink)
        }
        IconButton(enabled = status != null, onClick = { send { link.client.flipCamera() } }) {
            Icon(Icons.Outlined.Cameraswitch, "Switch between front and back camera")
        }
    }
    if (askSiren) Confirm(
        "Sound the siren?", "${link.name} makes a loud alarm sound until you stop it.", "Sound siren", { askSiren = false }
    ) { siren = true; send({ siren = false }) { link.client.siren(true) } }
}

private fun describe(s: CameraStatus?): String = when {
    s == null -> ""
    s.people > 0 -> "Person now"
    s.motion -> "Motion now"
    !s.recording -> "Live, but not recording"
    else -> "Live"
}

@Composable
fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

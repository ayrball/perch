package com.perch.cam.ui

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.PictureInPictureAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.CameraStatus
import com.perch.cam.viewer.LinkState

private val TILE = 18.dp

/** Every camera at once. */
@Composable
fun ColumnScope.Wall(links: List<CameraLink>, onOpen: (CameraLink) -> Unit) {
    KeepScreenOn()
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val columns = LocalViewer.current.layout.columns(links.size, landscape)
    val rows = links.chunked(columns)
    val fits = rows.size <= 4
    Column(
        Modifier.weight(1f).fillMaxWidth().then(if (fits) Modifier else Modifier.verticalScroll(rememberScrollState()))
            .padding(start = 8.dp, end = 8.dp, top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        rows.forEach { row ->
            Row(
                if (fits) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                row.forEach { link ->
                    key(link.id) {
                        val tile = Modifier.weight(1f).then(if (fits) Modifier.fillMaxHeight() else Modifier.aspectRatio(16f / 9f))
                        Tile(link, tile) { onOpen(link) }
                    }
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
    val person = status?.hasLivePerson == true
    Box(modifier.clickable(onClickLabel = "Open ${link.name}", onClick = onClick)) {
        LiveView(link, state, Modifier.fillMaxSize(), corner = TILE)
        if (person) Box(Modifier.fillMaxSize().border(3.dp, palette.accent, RoundedCornerShape(TILE)))
        PictureLabel(link.name, status, Modifier.align(Alignment.BottomStart))
    }
}

/** The camera's name and what it sees, on a soft shade so it can be read over any picture. */
@Composable
fun PictureLabel(name: String, status: CameraStatus?, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(bottomStart = TILE, bottomEnd = TILE)
    Row(
        modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xB3000000))), shape)
            .padding(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (status != null) Box(Modifier.padding(end = 8.dp).size(8.dp).background(if (status.recording) Color(0xFFFF5A4F) else Color(0xFFBDBDBD), CircleShape))
        Text(
            name, Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (status != null) Text(now(status), fontSize = 14.sp, color = if (status.hasLivePerson) Color(0xFFFFD02E) else Color.White)
    }
}

/** In a few words, what matters most now. */
fun now(s: CameraStatus): String = when {
    s.cameraUnavailable -> "Camera unavailable"
    s.people > 1 -> "${s.people} people"
    s.people == 1 -> "Person now"
    s.paused -> "Paused"
    s.motion -> "Motion now"
    !s.recording -> "Live, not recording"
    s.night -> "Live, night"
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

internal class MonitorMode(val landscape: Boolean, val active: Boolean, val toggle: () -> Unit)

@Composable
internal fun monitorFullscreen(enabled: Boolean): MonitorMode {
    val viewer = LocalViewer.current
    val landscape = enabled && !viewer.inPip &&
        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var full by remember(landscape, viewer.fullscreen) { mutableStateOf(landscape && viewer.fullscreen) }
    if (full) HideSystemBars()
    BackHandler(full) { full = false }
    return MonitorMode(landscape, full) { full = !full }
}

@Composable
internal fun ColumnScope.MonitorBox(mode: MonitorMode, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.weight(1f).fillMaxWidth()) {
        Column(Modifier.fillMaxSize(), content = content)
        MonitorControls(mode)
    }
}

@Composable
internal fun BoxScope.MonitorControls(mode: MonitorMode, onPip: (() -> Unit)? = null) {
    Row(Modifier.align(Alignment.TopEnd).padding(8.dp).background(Color(0x88000000), CircleShape)) {
        if (onPip != null) IconButton(onPip) {
            Icon(Icons.Outlined.PictureInPictureAlt, "Picture-in-picture", tint = Color.White)
        }
        if (mode.landscape) IconButton(mode.toggle) {
            Icon(
                if (mode.active) Icons.Outlined.FullscreenExit else Icons.Outlined.Fullscreen,
                if (mode.active) "Show controls" else "Full screen", tint = Color.White
            )
        }
    }
}

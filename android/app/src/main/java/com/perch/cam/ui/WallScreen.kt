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
    val columns = when {
        landscape -> if (links.size == 1) 1 else if (links.size <= 4) 2 else 3
        else -> if (links.size <= 4) 1 else 2
    }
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
        if (status != null) Text(now(status), fontSize = 14.sp, color = if (status.people > 0) Color(0xFFFFD02E) else Color.White)
    }
}

/** In a few words, what matters most now. */
fun now(s: CameraStatus): String = when {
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

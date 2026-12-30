package com.perch.cam.ui

import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.perch.cam.control.FamilyCode
import com.perch.cam.util.formatBytes
import com.perch.cam.viewer.CameraEvent
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.ClipState
import com.perch.cam.viewer.LinkState
import com.perch.cam.viewer.RecordingEntry
import com.perch.cam.viewer.RecordingPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import java.util.Date

internal fun RecordingEntry.locationLabel() = when {
    privateLocal -> "Owner only · No automatic Drive backup"
    event.clipState == ClipState.DRIVE_ONLY -> "Drive only"
    event.driveFileId != null -> "Phone and Drive"
    else -> "Camera phone"
}

internal fun RecordingEntry.playbackWarning() = when {
    privateLocal -> "Perch could not confirm why this clip was saved. Playback may be incomplete."
    recovered -> "Recovered recording. Playback may be incomplete."
    else -> null
}

internal fun CameraLink.hasOwnerCode() = FamilyCode.selector(client.token).isEmpty()

@Composable
internal fun RemoteRecordingsScreen(link: CameraLink, appScope: CoroutineScope, onBack: () -> Unit) {
    val state = link.state.collectAsState().value
    val offline = state == LinkState.Connecting || state == LinkState.Unreachable
    val owner = (state as? LinkState.Online)?.status?.access == "owner"
    if (!link.hasOwnerCode() || (!owner && !offline)) {
        Screen {
            TopBar("Recordings", onBack)
            Note("Connect as the camera owner to see recordings.", Modifier.padding(16.dp))
        }
        return
    }
    // Leaving this branch on sign-out or a role change discards the entire library.
    key(link, link.client.token) {
        var verified by remember { mutableStateOf(false) }
        if (owner) SideEffect { verified = true }
        if (offline && !verified) {
            Screen {
                TopBar("Recordings", onBack)
                Note("Camera offline. Waiting to reconnect…", Modifier.padding(16.dp))
            }
        } else {
            RecordingsScreen(link, appScope, onBack, offline)
        }
    }
}

// The API excludes the bound. No newer ID is possible above Long.MAX_VALUE.
private fun RecordingPage.firstPageBound(): Long? {
    val newest = items.firstOrNull()?.event?.clipId ?: return null
    return if (newest == Long.MAX_VALUE) null else newest + 1
}

@Composable
internal fun RecordingsScreen(link: CameraLink, appScope: CoroutineScope, onBack: () -> Unit, offline: Boolean = false) {
    val history = remember(link) { mutableStateListOf<Long?>() }
    var cursor by remember(link) { mutableStateOf<Long?>(null) }
    val before = cursor
    var request by remember(link) { mutableIntStateOf(0) }
    var page by remember(link, before, request) { mutableStateOf<RecordingPage?>(null) }
    var problem by remember(link, before, request) { mutableStateOf<String?>(null) }
    val list = key(link, before, request) { rememberLazyListState() }
    var selected by remember(link, before, request) { mutableStateOf<CameraEvent?>(null) }

    LaunchedEffect(link, before, request, offline) {
        if (offline || page != null) return@LaunchedEffect
        problem = null
        try {
            page = link.client.recordings(before)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = when ((e as? CameraHttpException)?.status) {
                404 -> "Older versions of Perch do not support Recordings. Update Perch on the camera phone."
                401, 403 -> "Connect as the camera owner to see recordings."
                else -> "Could not load recordings from ${link.name}."
            }
        }
    }

    val current = page
    val first = selected
    if (current != null && first != null) {
        val close = { selected = null }
        BackHandler(onBack = close)
        val events = remember(current) { current.items.map { it.event } }
        Box {
            ClipScreen(listOf(link), events, first, appScope, close, library = true)
            if (offline) Text(
                "Camera offline. Waiting to reconnect…",
                Modifier.align(Alignment.Center).background(Color.Black).padding(12.dp), color = Color.White
            )
        }
        return
    }

    Screen {
        TopBar("Recordings", onBack) {
            QuietButton("Refresh", enabled = !offline) {
                history.clear()
                cursor = null
                request++
            }
        }
        if (offline) Note("Camera offline. Waiting to reconnect…", Modifier.padding(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            QuietButton("Newer", enabled = !offline && history.isNotEmpty()) {
                if (history.isNotEmpty()) cursor = history.removeAt(history.lastIndex)
            }
            val next = current?.nextBefore?.takeIf { before == null || it < before }
            QuietButton("Older", enabled = !offline && next != null) {
                if (current != null && next != null && cursor == before) {
                    history.add(before ?: current.firstPageBound())
                    cursor = next
                }
            }
        }
        val error = problem
        when {
            offline && current == null -> Unit
            error != null -> {
                Note(error, Modifier.padding(16.dp), danger = true)
                QuietButton("Retry", Modifier.padding(horizontal = 16.dp)) { request++ }
            }
            current == null -> Note("Loading recordings…", Modifier.padding(16.dp))
            current.items.isEmpty() -> Note("No recordings found.", Modifier.padding(16.dp))
            else -> LazyColumn(state = list) {
                items(current.items) { entry ->
                    val event = entry.event
                    val context = LocalContext.current
                    val date = DateFormat.getMediumDateFormat(context).format(Date(event.timestamp))
                    Column(Modifier.fillMaxWidth().clickable(enabled = !offline) { selected = event }.padding(16.dp)) {
                        Text("$date · ${clockTime(context, event.timestamp)}", fontSize = 16.sp)
                        Note("${DateUtils.formatElapsedTime(entry.seconds)} · ${formatBytes(entry.bytes)} · ${entry.locationLabel()}")
                        entry.playbackWarning()?.let { Note(it, danger = true) }
                    }
                    Line()
                }
            }
        }
    }
}

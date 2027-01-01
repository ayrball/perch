package com.perch.cam.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SkipPrevious
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.perch.cam.viewer.CameraClient
import com.perch.cam.viewer.CameraEvent
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.ClipState
import com.perch.cam.viewer.EventKind
import com.perch.cam.viewer.LinkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val LEAD_IN_MS = 3_000L

internal fun clipSignedOut(previous: Boolean, state: LinkState, refused: Boolean): Boolean = when {
    refused || state == LinkState.SignedOut -> true
    state is LinkState.Online -> false
    else -> previous
}

// A replacement tunnel can have the same Online status. Only recheck the local address here.
// The shared link owns discovery. Give it up to a minute before showing Retry.
internal suspend fun awaitClipPlayback(
    states: StateFlow<LinkState>, allowed: () -> Boolean, resolve: () -> CameraClient.Playback?
): CameraClient.Playback? {
    for (attempt in 0..60) {
        currentCoroutineContext().ensureActive()
        val state = states.value
        if (state == LinkState.SignedOut || !allowed()) return null
        if (state is LinkState.Online) resolve()?.let { return it }
        if (attempt < 60) withTimeoutOrNull(1_000) { states.first { it != state } }
    }
    return null
}

internal fun clipUnavailableMessage(state: ClipState, paired: Boolean, family: Boolean): String = when {
    !paired -> "This camera pairing is no longer available."
    state == ClipState.RECORDING -> "The camera is still recording this clip.\nIt plays here when it is finished."
    state == ClipState.DRIVE_ONLY -> "This clip is no longer on the camera phone.\nIt is saved in Google Drive."
    state == ClipState.DELETED -> "This clip was deleted to make space."
    family -> "No clip is available on the camera phone."
    else -> "There is no clip for this event."
}

/** Step through the day or the current recordings page in the supplied order. */
@Suppress("UNUSED_PARAMETER") // Keep appScope for existing callers. ViewerSession owns downloads.
@Composable
fun ClipScreen(
    links: List<CameraLink>, events: List<CameraEvent>, first: CameraEvent, appScope: CoroutineScope,
    onBack: () -> Unit, library: Boolean = false
) =
    Screen(video = true) {
        KeepScreenOn()
        val context = LocalContext.current
        val playable = remember(events, library) {
            if (library) events else events.filter { it.kind != EventKind.SYSTEM }
        }
        var index by remember(playable, first) {
            mutableIntStateOf(playable.indexOfFirst { if (library) it.clipId == first.clipId else it.key == first.key }.coerceAtLeast(0))
        }
        val listed = playable.getOrNull(index) ?: run {
            TopBar("Clip", onBack)
            Note("No clip available.", Modifier.padding(16.dp))
            return@Screen
        }
        val link = links.firstOrNull { it.id == listed.cameraId && it.current != null }
        val family = link?.client?.isFamily != false
        var current by remember(link, listed.key, listed.clipId) { mutableStateOf(listed) }
        val event = current.forViewer(family)

        // Only the shared link polls for recovery after a refusal. A network outage cannot clear it.
        var signedOut by remember(link) {
            mutableStateOf(link != null && clipSignedOut(false, link.state.value, link.client.playbackRefused))
        }
        WhileVisible(link) {
            if (link != null) link.state.collect { state ->
                signedOut = clipSignedOut(signedOut, state, link.client.playbackRefused)
            }
        }

        // Asks again while the camera is still writing this clip.
        WhileVisible(listed.key, listed.clipId, link, family, signedOut) {
            while (!signedOut && link != null && current.clipState == ClipState.RECORDING) {
                delay(3_000)
                try {
                    link.client.events(current.timestamp, current.timestamp + 1).firstOrNull { it.id == current.id }?.let { current = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // the camera is away for a moment; ask again
                }
            }
        }

        val downloads = LocalViewer.current.downloads

        TopBar("${link?.name ?: "Camera"}, ${clockTime(context, event.timestamp)}", onBack)

        val move: (Int) -> Unit = { by -> index = (index + by).coerceIn(playable.indices) }
        val older = index < playable.lastIndex
        val newer = index > 0
        val clipId = event.clipId
        if (!signedOut && event.clipState == ClipState.READY && link != null && clipId != null) {
            key(link, clipId, event.id) {
                Player(link, clipId, if (library) 0 else (event.timestamp - event.clipStart - LEAD_IN_MS).coerceAtLeast(0).toInt(), Modifier.weight(1f), older, newer, move)
            }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    if (signedOut) "Signed out of this camera. Scan the camera code again."
                    else clipUnavailableMessage(event.clipState, link != null, family),
                    Modifier.padding(24.dp), textAlign = TextAlign.Center, color = palette.muted, fontSize = 16.sp, lineHeight = 23.sp
                )
            }
            Steps(older, newer, move) {}
        }
        if (signedOut) return@Screen

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (event.clipBackedUp && event.driveFileId != null) "Saved to Drive" else if (link != null && event.clipState == ClipState.READY) "On the camera phone" else "",
                Modifier.weight(1f), color = palette.muted, fontSize = 15.sp
            )
            if (event.kind == EventKind.MESSAGE && link != null && !family) {
                val voice = rememberVoicePlayer(link, event.key, event.clipId)
                val voiceScope = rememberCoroutineScope()
                val playing = voice.playing == event.key
                QuietButton(if (playing) "Stop" else "Hear message") {
                    if (voice.playing == event.key) voice.stop() else voiceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            voice.play(event.key) { link.client.visitorMessage(event.id) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            Toast.makeText(context, "The message can't be played now.", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            if (event.clipState == ClipState.READY && link != null && clipId != null && event.cameraId == link.id) {
                QuietButton("Download", enabled = !downloads.busy) {
                    val filename = "${link.name} ${clockTime(context, event.timestamp)}.mp4".replace(Regex("[\\\\/:*?\"<>|]"), "-")
                    downloads.choose(link, clipId, filename)
                }
            } else event.driveFileId?.takeIf { event.clipState == ClipState.DRIVE_ONLY }?.let { id ->
                QuietButton("Open in Drive") {
                    if (link?.client?.isFamily != false) return@QuietButton
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com/file/d/$id/view"))) }
                        .onFailure { Toast.makeText(context, "No app can open Google Drive", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

@Composable
private fun Player(
    link: CameraLink, clipId: Long, startAt: Int, modifier: Modifier, older: Boolean, newer: Boolean, move: (Int) -> Unit
) {
    val context = LocalContext.current
    val path = "/api/clips/$clipId/video"
    var position by remember { mutableIntStateOf(startAt) }
    var playWhenReady by remember { mutableStateOf(true) }
    var attempt by remember(link) { mutableIntStateOf(0) }
    val video = remember(link, attempt) {
        VideoView(context).apply { setAudioFocusRequest(android.media.AudioManager.AUDIOFOCUS_NONE) }
    }
    var address by remember(video) { mutableStateOf<String?>(null) }
    var length by remember(video) { mutableIntStateOf(0) }
    var dragging by remember(video) { mutableStateOf(false) }
    var dragTo by remember(video) { mutableFloatStateOf(0f) }
    var playing by remember(video) { mutableStateOf(false) }
    var failed by remember(video) { mutableStateOf(false) }

    // Consume each outage once. Routine online status updates must not restart playback.
    var offline by remember(link) { mutableStateOf(false) }
    WhileVisible(link, video) {
        link.state.collect { state ->
            when (state) {
                LinkState.Connecting, LinkState.Unreachable -> offline = true
                LinkState.SignedOut -> offline = false
                is LinkState.Online -> if (offline) {
                    offline = false
                    val current = link.client.url(path)
                    if (failed || (address != null && current != null && current != address)) attempt++
                }
            }
        }
    }

    WhileVisible(video) {
        fun allowed() = link.current != null && !link.client.playbackRefused
        val playback = awaitClipPlayback(link.state, ::allowed) { link.client.playback(clipId) }
        if (playback == null) {
            if (allowed() && link.state.value != LinkState.SignedOut) failed = true
            return@WhileVisible
        }
        try {
            playback.withSource { source, headers ->
                ensureActive()
                if (!allowed() || link.state.value == LinkState.SignedOut) return@withSource
                if (!playback.current()) {
                    attempt++
                    return@withSource
                }
                if (link.state.value !is LinkState.Online) {
                    failed = true
                    return@withSource
                }
                address = playback.url
                video.setOnPreparedListener { p ->
                    if (!playback.current()) return@setOnPreparedListener
                    length = p.duration
                    // An event near the end of a short clip still shows something.
                    video.seekTo(position.coerceIn(0, (p.duration - 1_000).coerceAtLeast(0)))
                    if (playWhenReady) video.start()
                }
                video.setOnCompletionListener { position = length; playWhenReady = false }
                video.setOnErrorListener { _, _, _ -> failed = true; true }
                try {
                    video.setVideoURI(Uri.parse(source), headers)
                    while (allowed() && link.state.value != LinkState.SignedOut) {
                        if (!playback.current()) {
                            // A replacement network can have the same URL and Online state.
                            attempt++
                            break
                        }
                        if (failed) break
                        playing = video.isPlaying
                        if (playing && !dragging) position = video.currentPosition
                        delay(200)
                    }
                } finally {
                    video.stopPlayback()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    DisposableEffect(video) { onDispose { video.stopPlayback() } }

    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (failed) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("The clip can't be played.\nCheck that the camera phone is on.", color = palette.muted, textAlign = TextAlign.Center, fontSize = 16.sp)
                QuietButton("Retry") {
                    playWhenReady = true
                    attempt++
                }
            }
        } else key(video) { AndroidView({ video }) }
    }
    val shown = if (dragging) dragTo.toInt() else position
    @OptIn(ExperimentalMaterial3Api::class)
    Slider(
        thumb = { Box(Modifier.size(16.dp).background(palette.accent, CircleShape)) },
        track = { s ->
            val done = if (s.valueRange.endInclusive > 0f) s.value / s.valueRange.endInclusive else 0f
            Box(Modifier.fillMaxWidth().height(4.dp).background(palette.line, CircleShape)) {
                Box(Modifier.fillMaxWidth(done.coerceIn(0f, 1f)).height(4.dp).background(palette.accent, CircleShape))
            }
        },
        value = shown.toFloat().coerceIn(0f, length.toFloat().coerceAtLeast(1f)),
        onValueChange = { dragging = true; dragTo = it },
        onValueChangeFinished = { position = dragTo.toInt(); video.seekTo(position); dragging = false },
        valueRange = 0f..length.toFloat().coerceAtLeast(1f), enabled = length > 0,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics { contentDescription = "Position in the clip" }
    )
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(playTime(shown), color = palette.muted, fontSize = 13.sp)
        Text(playTime(length), color = palette.muted, fontSize = 13.sp)
    }
    Steps(older, newer, move) {
        IconButton(enabled = length > 0 && !failed, modifier = Modifier.size(64.dp), onClick = {
            playWhenReady = !video.isPlaying
            if (!playWhenReady) video.pause() else {
                if (position >= length - 300) { position = 0; video.seekTo(0) }
                video.start()
            }
        }) {
            Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (playing) "Pause" else "Play", Modifier.size(40.dp), tint = palette.accent)
        }
    }
}

/** The list is newest first, but "previous" means earlier in the day. */
@Composable
private fun Steps(older: Boolean, newer: Boolean, move: (Int) -> Unit, middle: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ move(1) }, enabled = older) { Icon(Icons.Outlined.SkipPrevious, "Previous event", Modifier.size(30.dp)) }
        middle()
        IconButton({ move(-1) }, enabled = newer) { Icon(Icons.Outlined.SkipNext, "Next event", Modifier.size(30.dp)) }
    }
}

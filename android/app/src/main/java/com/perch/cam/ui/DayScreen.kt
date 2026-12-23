package com.perch.cam.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Pets
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import android.widget.Toast
import kotlinx.coroutines.launch
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.perch.cam.viewer.CameraEvent
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.Day
import com.perch.cam.viewer.EventKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

data class DayEvents(val events: List<CameraEvent>, val missing: List<String>)

/** All cameras' events of one day, newest first. A camera that is away does not hide the others. */
private suspend fun load(links: List<CameraLink>, day: Day): DayEvents = coroutineScope {
    val results = links.map { link ->
        async {
            try {
                link to link.client.events(day.from, day.to)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                link to null
            }
        }
    }.awaitAll()
    DayEvents(
        results.flatMap { it.second.orEmpty() }.sortedByDescending { it.timestamp },
        results.filter { it.second == null }.map { it.first.name }
    )
}

/** One large camera and what happened that day. [live] is off when the camera phone looks at itself. */
@Composable
fun ColumnScope.DayView(links: List<CameraLink>, live: Boolean, onLive: (CameraLink) -> Unit = {}, onOpen: (List<CameraEvent>, CameraEvent) -> Unit) {
    var selectedId by rememberSaveable { mutableStateOf(links.first().id) }
    val selected = links.firstOrNull { it.id == selectedId } ?: links.first()
    var daysBack by rememberSaveable { mutableStateOf(0) }
    val zone = ZoneId.systemDefault()
    var today by remember { mutableStateOf(LocalDate.now(zone)) }
    val day = remember(today, daysBack, zone) { Day(today.minusDays(daysBack.toLong()), zone) }
    var isLive by remember(selected) { mutableStateOf(false) }
    var loaded by remember(day, links) { mutableStateOf<DayEvents?>(null) }

    WhileVisible(day, links) {
        while (true) {
            val date = LocalDate.now(zone)
            // Today moves on at midnight, but an earlier day on screen stays that day.
            if (daysBack > 0) daysBack += ChronoUnit.DAYS.between(today, date).toInt()
            today = date
            loaded = load(links, day)
            delay(if (daysBack == 0 || loaded?.missing?.isNotEmpty() == true) 10_000L else 60_000L)
        }
    }

    val events: @Composable (Modifier) -> Unit = { m ->
        Column(m) {
            DayHeader(dayName(day.date, today), canGoForward = daysBack > 0, onBack = { daysBack++ }, onForward = { daysBack-- })
            HourBars(day.hours(loaded?.events.orEmpty()), Modifier.padding(horizontal = 16.dp))
            EventList(links, loaded, daysBack == 0, onOpen)
        }
    }

    if (!live) {
        events(Modifier.weight(1f))
    } else if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE) {
        Row(Modifier.weight(1f)) {
            Column(Modifier.weight(1f)) {
                CameraPicker(links, selected, isLive) { selectedId = it.id }
                LiveOf(selected, Modifier.weight(1f).fillMaxWidth().padding(start = 16.dp, bottom = 8.dp), { onLive(selected) }) { isLive = it }
            }
            events(Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        CameraPicker(links, selected, isLive) { selectedId = it.id }
        LiveOf(selected, Modifier.fillMaxWidth().padding(horizontal = 16.dp).aspectRatio(16f / 9f), { onLive(selected) }) { isLive = it }
        events(Modifier.weight(1f))
    }
}

@Composable
private fun LiveOf(link: CameraLink, modifier: Modifier, onOpen: () -> Unit, onLive: (Boolean) -> Unit) {
    val state by link.state.whileVisible()
    LiveView(link, state, modifier.clickable(onClickLabel = "Open ${link.name}", onClick = onOpen), corner = 18.dp, onLive = onLive)
}

@Composable
private fun CameraPicker(links: List<CameraLink>, selected: CameraLink, isLive: Boolean, onPick: (CameraLink) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.then(if (links.size > 1) Modifier.clickable(onClickLabel = "Choose a camera") { open = true } else Modifier)
                    .heightIn(min = 56.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(selected.name, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                if (links.size > 1) Icon(Icons.Outlined.ExpandMore, null, Modifier.padding(start = 4.dp))
            }
            DropdownMenu(open, { open = false }) {
                links.forEach { l ->
                    DropdownMenuItem({ Text(l.name, fontSize = 16.sp) }, onClick = { open = false; onPick(l) })
                }
            }
        }
        if (isLive) Text("Live", color = palette.accent, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun DayHeader(title: String, canGoForward: Boolean, onBack: () -> Unit, onForward: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        IconButton(onBack) { Icon(Icons.Outlined.ChevronLeft, "Day before") }
        IconButton(onForward, enabled = canGoForward) { Icon(Icons.Outlined.ChevronRight, "Day after") }
    }
}

@Composable
private fun HourBars(hours: List<Day.Hour>, modifier: Modifier) {
    val person = palette.accent
    val other = palette.bar
    val line = palette.line
    val total = hours.sumOf { it.events }
    val busiest = hours.withIndex().maxByOrNull { it.value.events }
    val summary = if (total == 0) "No events" else
        "$total events. Most between ${busiest!!.index} and ${busiest.index + 1} o'clock, 24 hour clock."
    Column(modifier.semantics(mergeDescendants = true) { contentDescription = summary }) {
        Canvas(Modifier.fillMaxWidth().height(44.dp)) {
            val slot = size.width / 24
            val top = hours.maxOf { it.events }.coerceAtLeast(1)
            hours.forEachIndexed { i, h ->
                // An hour with one event still shows next to an hour with a hundred.
                val height = if (h.events == 0) 2.dp.toPx() else maxOf(6.dp.toPx(), size.height * h.events / top)
                drawRoundRect(
                    if (h.events == 0) line else if (h.withPerson) person else other,
                    Offset(i * slot + 1.5.dp.toPx(), size.height - height), Size(slot - 3.dp.toPx(), height), CornerRadius(1.5.dp.toPx())
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf("12 am", "Noon", "12 am").forEach { Text(it, fontSize = 12.sp, color = palette.muted) }
        }
    }
}

@Composable
private fun EventList(links: List<CameraLink>, loaded: DayEvents?, isToday: Boolean, onOpen: (List<CameraEvent>, CameraEvent) -> Unit) {
    val names = links.associateBy { it.id }
    val player = rememberVoicePlayer()
    var filter by rememberSaveable { mutableStateOf<EventKind?>(null) }
    val kinds = EventKind.entries.filter { k -> k != EventKind.SYSTEM && loaded?.events.orEmpty().any { it.kind == k } }
    val shown = loaded?.events.orEmpty().filter { filter !in kinds || it.kind == filter }
    if (kinds.size > 1) Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Chip("All", filter !in kinds) { filter = null }
        kinds.forEach { k -> Chip(k.plural(), filter == k) { filter = k } }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        if (loaded == null) {
            item { Note("Loading", Modifier.padding(16.dp)) }
            return@LazyColumn
        }
        if (loaded.missing.isNotEmpty()) item {
            Note("Can't reach ${loaded.missing.joinToString()}. Its events are missing here.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), danger = true)
        }
        if (loaded.events.isEmpty() && loaded.missing.size < links.size) item {
            Note(if (isToday) "Nothing has happened today." else "Nothing happened on this day.", Modifier.padding(16.dp))
        }
        items(shown, key = { it.key }) { e ->
            EventRow(e, names[e.cameraId], showCamera = links.size > 1, player) { onOpen(shown, e) }
        }
    }
}

@Composable
private fun Chip(text: String, on: Boolean, onClick: () -> Unit) = Box(
    Modifier.heightIn(min = 40.dp).clip(CircleShape).background(if (on) palette.ink else palette.quiet)
        .selectable(on, role = Role.RadioButton, onClick = onClick).padding(horizontal = 16.dp),
    contentAlignment = Alignment.Center
) { Text(text, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = if (on) palette.background else palette.ink) }

private fun EventKind.plural(): String = when (this) {
    EventKind.PERSON -> "People"
    EventKind.MOTION -> "Motion"
    EventKind.PET -> "Pets"
    EventKind.VEHICLE -> "Vehicles"
    EventKind.MESSAGE -> "Messages"
    EventKind.SYSTEM -> "Camera"
}

private fun CameraEvent.icon(): ImageVector = when (kind) {
    EventKind.PERSON -> Icons.Outlined.Person
    EventKind.MOTION -> Icons.Outlined.Sensors
    EventKind.PET -> Icons.Outlined.Pets
    EventKind.VEHICLE -> Icons.Outlined.DirectionsCar
    EventKind.MESSAGE -> Icons.Outlined.Mic
    EventKind.SYSTEM -> if (isGreeting) Icons.Outlined.RecordVoiceOver else Icons.Outlined.Info
}

fun CameraEvent.label(): String = when (kind) {
    EventKind.PERSON -> title.takeIf { it.endsWith("people") } ?: "Person"
    EventKind.MOTION -> "Motion"
    else -> title.ifBlank { "Camera message" }
}

@Composable
private fun EventRow(event: CameraEvent, link: CameraLink?, showCamera: Boolean, player: VoicePlayer, onClick: () -> Unit) {
    val context = LocalContext.current
    val system = event.kind == EventKind.SYSTEM
    val scope = rememberCoroutineScope()
    val strong = event.kind == EventKind.PERSON || event.kind == EventKind.MESSAGE
    Row(
        (if (system) Modifier else Modifier.clickable(onClickLabel = "Play clip", onClick = onClick))
            .fillMaxWidth().padding(horizontal = 16.dp, vertical = if (system) 10.dp else 7.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        if (system) Box(Modifier.width(128.dp), contentAlignment = Alignment.CenterEnd) { Icon(event.icon(), null, Modifier.size(20.dp), tint = palette.muted) }
        else Snapshot(event, link)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!system) Icon(event.icon(), null, Modifier.padding(end = 6.dp).size(18.dp), tint = if (strong) palette.accent else palette.muted)
                Text(event.label(), fontSize = if (system) 14.sp else 16.sp, fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal, maxLines = 2)
            }
            Note(clockTime(context, event.timestamp) + if (showCamera && link != null) ", ${link.name}" else "")
            if (system && event.description.isNotBlank()) Note(event.description)
        }
        if (event.kind == EventKind.MESSAGE && link != null) {
            val playing = player.playing == event.key
            IconButton({
                if (playing) player.stop() else scope.launch {
                    try {
                        player.play(event.key, link.client.visitorMessage(event.id))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        Toast.makeText(context, "The message can't be played now.", Toast.LENGTH_LONG).show()
                    }
                }
            }) { Icon(if (playing) Icons.Outlined.StopCircle else Icons.Outlined.PlayCircle, if (playing) "Stop" else "Hear the message", Modifier.size(32.dp), tint = palette.accent) }
        }
    }
}

private val snapshots = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

@Composable
private fun Snapshot(event: CameraEvent, link: CameraLink?) {
    val picture by produceState(snapshots.get(event.key), event.key) {
        if (value != null || link == null || !event.hasSnapshot) return@produceState
        value = try {
            val bytes = link.client.snapshot(event.id)
            withContext(Dispatchers.Default) { thumbnail(bytes) }?.also { snapshots.put(event.key, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    Box(Modifier.size(128.dp, 72.dp).clip(RoundedCornerShape(12.dp)).background(palette.quiet)) {
        picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

private fun thumbnail(jpeg: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= 360) sample *= 2
    return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

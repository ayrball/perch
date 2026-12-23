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
import androidx.compose.material.icons.outlined.ExpandMore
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
fun ColumnScope.DayView(links: List<CameraLink>, live: Boolean, onOpen: (List<CameraEvent>, CameraEvent) -> Unit) {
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
                LiveOf(selected, Modifier.weight(1f).fillMaxWidth()) { isLive = it }
            }
            events(Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        CameraPicker(links, selected, isLive) { selectedId = it.id }
        LiveOf(selected, Modifier.fillMaxWidth().aspectRatio(16f / 9f)) { isLive = it }
        events(Modifier.weight(1f))
    }
}

@Composable
private fun LiveOf(link: CameraLink, modifier: Modifier, onLive: (Boolean) -> Unit) {
    val state by link.state.whileVisible()
    LiveView(link, state, modifier, onLive = onLive)
}

@Composable
private fun CameraPicker(links: List<CameraLink>, selected: CameraLink, isLive: Boolean, onPick: (CameraLink) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.then(if (links.size > 1) Modifier.clickable(onClickLabel = "Choose a camera") { open = true } else Modifier)
                    .heightIn(min = 52.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(selected.name, fontSize = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1)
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
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.Medium)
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
        items(loaded.events, key = { it.key }) { e ->
            EventRow(e, names[e.cameraId], showCamera = links.size > 1) { onOpen(loaded.events, e) }
        }
    }
}

fun CameraEvent.label(): String = when (kind) {
    EventKind.PERSON -> "Person"
    EventKind.MOTION -> "Motion"
    EventKind.SYSTEM -> title.ifBlank { "Camera message" }
}

@Composable
private fun EventRow(event: CameraEvent, link: CameraLink?, showCamera: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val system = event.kind == EventKind.SYSTEM
    Column(if (system) Modifier else Modifier.clickable(onClickLabel = "Play clip", onClick = onClick)) {
        Line()
        Row(
            Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            Text(clockTime(context, event.timestamp), Modifier.width(72.dp), fontSize = 14.sp, color = palette.muted)
            if (!system) Snapshot(event, link)
            Column(Modifier.weight(1f)) {
                Text(event.label(), fontSize = 16.sp, fontWeight = if (event.kind == EventKind.PERSON) FontWeight.Medium else FontWeight.Normal)
                if (system) Note(event.description) else if (showCamera && link != null) Note(link.name)
            }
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
    Box(Modifier.size(80.dp, 48.dp).clip(RoundedCornerShape(4.dp)).background(palette.quiet)) {
        picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

private fun thumbnail(jpeg: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= 240) sample *= 2
    return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

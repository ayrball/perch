package com.perch.cam.ui

import com.perch.cam.viewer.CameraEvent
import com.perch.cam.viewer.Day
import com.perch.cam.viewer.EventKind
import java.time.Instant

internal enum class WallLayout(val label: String) {
    AUTO("Automatic"), STACK("Single column"), GRID("Two columns"), DENSE("Three columns");

    fun columns(count: Int, landscape: Boolean): Int = when (this) {
        STACK -> 1
        GRID -> 2
        DENSE -> 3
        AUTO -> if (landscape) {
            if (count <= 4) 2 else 3
        } else if (count <= 4) 1 else 2
    }.coerceAtMost(count).coerceAtLeast(1)
}

internal fun cameraOrder(saved: List<String>, paired: List<String>): List<String> =
    (saved.intersect(paired.toSet()) + paired).toList()

internal fun List<String>.moveCamera(id: String, offset: Int): List<String> {
    val index = indexOf(id)
    if (index < 0 || index + offset !in indices) return this
    return toMutableList().apply { add(index + offset, removeAt(index)) }
}

internal fun hourAt(fraction: Float) = (fraction * 24).toInt().coerceIn(0, 23)

internal class Timeline(day: Day, events: List<CameraEvent>, hour: Int?, kind: EventKind?) {
    private val start = day.from
    private val end = day.to
    private val all = events.filter { it.timestamp in start until end }
    private val activity = all.filter { it.kind != EventKind.SYSTEM }
    val counts = activity.groupingBy { it.kind }.eachCount()
    val hours = day.hours(activity.filter { kind == null || it.kind == kind })
    val peak = hours.indices.maxByOrNull { hours[it].events }?.takeIf { hours[it].events > 0 }
    val shown = all.filter {
        (kind == null || it.kind == kind) &&
            (hour == null || (it.kind != EventKind.SYSTEM && Instant.ofEpochMilli(it.timestamp).atZone(day.zone).hour == hour))
    }
}

internal fun canReview(access: String?) = access == "owner" || access == "clips"

/** Describe observed events without inferring who somebody is or what they intended. */
internal fun activityDigest(events: List<CameraEvent>, camera: (String) -> String, time: (Long) -> String): String {
    val ordered = events.filterNot { it.ongoing }.sortedByDescending { it.timestamp }
    val delivery = ordered.firstOrNull { it.title == "Possible delivery" }
    val visitor = ordered.firstOrNull { it.kind == EventKind.PERSON && (delivery == null ||
        (it.cameraId == delivery.cameraId && delivery.timestamp - it.timestamp in 0L..300_000L)) }
    val message = ordered.firstOrNull { it.kind == EventKind.MESSAGE }
    val sound = ordered.firstOrNull { it.title in setOf("Possible alarm", "Possible barking", "Possible breaking sound") }
    fun line(event: CameraEvent, label: String) = "$label at ${camera(event.cameraId)} at ${time(event.timestamp)}."
    return listOfNotNull(
        sound?.let { line(it, it.title) },
        delivery?.let { line(it, if (visitor == null) "Possible delivery" else "Possible delivery after a person appeared") },
        message?.let { line(it, "Visitor message") },
        if (delivery == null) visitor?.let { line(it, "Last person detected") } else null
    ).take(2).joinToString(" ")
}

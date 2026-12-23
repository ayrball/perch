package com.perch.cam.viewer

import com.perch.cam.data.ViewerAlerts

/** Which events a viewer phone shows as a notification. */
object AlertFilter {

    /** Older than this is history, not an alert. */
    const val STILL_NEWS_MS = 6 * 60 * 60_000L

    fun wants(event: CameraEvent, choice: ViewerAlerts): Boolean = when {
        choice == ViewerAlerts.OFF || event.ongoing -> false
        event.kind == EventKind.PERSON || event.kind == EventKind.MESSAGE -> true
        event.kind == EventKind.SYSTEM -> !event.isGreeting // the camera has a problem
        else -> choice == ViewerAlerts.ALL
    }

    /** After a time without connection: what is new and still worth showing, oldest first. */
    fun missed(events: List<CameraEvent>, lastId: Long, choice: ViewerAlerts, nowMs: Long): List<CameraEvent> =
        events.filter { it.id > lastId && nowMs - it.timestamp < STILL_NEWS_MS && wants(it, choice) }.sortedBy { it.id }
}

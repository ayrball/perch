package com.perch.cam.viewer

import com.perch.cam.data.ViewerAlerts
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/** One camera, one serial consumer. Open the event stream before loading the gap in its history. */
internal class AlertDelivery(
    private val cameraId: String,
    private val read: () -> Long,
    private val save: suspend (Long) -> Unit,
    private val choice: () -> ViewerAlerts,
    private val clock: () -> Long = System::currentTimeMillis,
    private val notify: suspend (CameraEvent, Int, Long) -> Unit
) {
    private var firstAttempt: Long? = null

    suspend fun catchUp(cameraNow: Long, fetch: suspend (Long, Long) -> List<CameraEvent>) {
        // Use the same clock that recorded these events. The two phones can disagree.
        val viewerNow = clock()
        val since = firstAttempt ?: cameraNow.also { firstAttempt = it }
        val end = cameraNow.coerceAtMost(Long.MAX_VALUE - 60_000) + 60_000
        val events = fetch((cameraNow - AlertFilter.STILL_NEWS_MS).coerceAtLeast(0), end)
        currentCoroutineContext().ensureActive()
        if (events.any { it.cameraId != cameraId }) throw IOException("Unexpected event camera")
        val newest = events.maxOfOrNull { it.id } ?: 0L
        val last = read()
        // Never replay old history on first pairing or after the camera has reset its database.
        // Events captured since the status request are already part of this viewing session.
        // Snapshot processing may reorder database inserts. An old event with a larger ID
        // must not hide another event captured since the first attempt.
        val missed = if (last in 0L..newest) AlertFilter.missed(events, last, choice(), cameraNow)
            else AlertFilter.missed(events.filter { it.timestamp >= since }, 0L, choice(), cameraNow)
        missed.maxWithOrNull(compareBy<CameraEvent> { it.timestamp }.thenBy { it.id })
            ?.let {
                // Translate only the notification time. Day and recorded metadata keep camera time.
                val age = (cameraNow - it.timestamp).coerceIn(0L, AlertFilter.STILL_NEWS_MS)
                notify(it, missed.size - 1, viewerNow - age)
            }
        save(newest)
        firstAttempt = null
    }

    suspend fun live(event: CameraEvent) {
        currentCoroutineContext().ensureActive()
        if (event.cameraId != cameraId) return
        if (event.id <= read()) return // Already in the catch-up response or repeated by the camera.
        if (AlertFilter.wants(event, choice())) notify(event, 0, clock())
        // An interrupted snapshot or failed notification must be retried on the next connection.
        save(event.id)
    }
}

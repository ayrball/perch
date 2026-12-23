package com.perch.cam.detection

/** Turns something that is seen many times a second into a few events. */
class Occurrence {
    enum class Event { NEW, ONGOING }

    private var lastSeenMs = Long.MIN_VALUE / 2
    private var lastEventMs = Long.MIN_VALUE / 2

    /**
     * Null when no event is due. Every saved clip should get one, so an event comes again after a
     * pause and now and then while it goes on. Only a NEW one is worth a notification.
     */
    @Synchronized
    fun seen(nowMs: Long): Event? {
        val away = nowMs - lastSeenMs
        lastSeenMs = nowMs
        val since = nowMs - lastEventMs
        if (since < SHORTEST_MS || (away < PAUSE_MS && since < REPEAT_MS)) return null
        lastEventMs = nowMs
        return if (away >= NEW_AFTER_MS) Event.NEW else Event.ONGOING
    }

    @Synchronized
    fun seenWithin(nowMs: Long, ms: Long) = nowMs - lastSeenMs < ms

    private companion object {
        const val SHORTEST_MS = 30_000L
        const val PAUSE_MS = 10_000L
        const val REPEAT_MS = 120_000L
        const val NEW_AFTER_MS = 60_000L
    }
}

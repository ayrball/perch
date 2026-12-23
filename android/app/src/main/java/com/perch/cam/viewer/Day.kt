package com.perch.cam.viewer

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One calendar day in the viewer's time zone. A day can have 23 or 25 hours. */
data class Day(val date: LocalDate, val zone: ZoneId) {
    val from: Long get() = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val to: Long get() = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    data class Hour(val events: Int, val withPerson: Boolean)

    /** 24 clock hours, for the bar chart. */
    fun hours(events: List<CameraEvent>): List<Hour> {
        val count = IntArray(24)
        val person = BooleanArray(24)
        for (e in events) {
            if (e.kind == EventKind.SYSTEM || e.timestamp !in from until to) continue
            val h = Instant.ofEpochMilli(e.timestamp).atZone(zone).hour
            count[h]++
            if (e.kind == EventKind.PERSON) person[h] = true
        }
        return List(24) { Hour(count[it], person[it]) }
    }

    companion object {
        fun today(zone: ZoneId = ZoneId.systemDefault()) = Day(LocalDate.now(zone), zone)
    }
}

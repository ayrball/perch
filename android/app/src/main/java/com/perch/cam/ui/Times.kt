package com.perch.cam.ui

import android.content.Context
import android.text.format.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

/** "6:42 pm" or "18:42", as the phone is set. */
fun clockTime(context: Context, ms: Long): String = DateFormat.getTimeFormat(context).format(Date(ms))

fun dayName(date: LocalDate, today: LocalDate): String = when (date) {
    today -> "Today"
    today.minusDays(1) -> "Yesterday"
    else -> date.format(DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault()))
}

fun ago(ms: Long, now: Long, context: Context): String {
    val minutes = (now - ms) / 60_000
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 24 * 60 -> "${minutes / 60} h ago"
        else -> {
            val zone = ZoneId.systemDefault()
            val day = dayName(Instant.ofEpochMilli(ms).atZone(zone).toLocalDate(), LocalDate.now(zone))
            "${day.replaceFirstChar { if (day == "Yesterday") it.lowercase() else it.toString() }}, ${clockTime(context, ms)}"
        }
    }
}

/** 75_000 ms is "1:15". */
fun playTime(ms: Int): String = "%d:%02d".format(Locale.US, ms / 60_000, ms / 1000 % 60)

package com.perch.cam.detection

import android.content.Context

/** Local to this camera phone. Never included in the remote settings payload. */
internal class DetectionPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("perch_detection", Context.MODE_PRIVATE)
    val zones get() = prefs.getInt("zones", Zones.ALL) and Zones.ALL

    private val defaults = DetectionSettings()

    private fun profile(key: String, fallback: PowerProfile): PowerProfile {
        val name = prefs.getString(key, null)
        return PowerProfile.entries.find { it.name == name } ?: fallback
    }

    fun read(): DetectionSettings {
        return DetectionSettings(
            zones = zones,
            limitGreetings = prefs.getBoolean("limitGreetings", defaults.limitGreetings),
            greetStart = prefs.getInt("greetStart", defaults.greetStart),
            greetEnd = prefs.getInt("greetEnd", defaults.greetEnd),
            adaptive = prefs.getBoolean("adaptive", defaults.adaptive),
            schedule = prefs.getBoolean("schedule", defaults.schedule),
            dayStart = prefs.getInt("dayStart", defaults.dayStart),
            nightStart = prefs.getInt("nightStart", defaults.nightStart),
            day = profile("day", defaults.day),
            night = profile("night", defaults.night)
        )
    }

    fun save(s: DetectionSettings) {
        prefs.edit()
            .putInt("zones", s.zones)
            .putBoolean("limitGreetings", s.limitGreetings)
            .putInt("greetStart", s.greetStart)
            .putInt("greetEnd", s.greetEnd)
            .putBoolean("adaptive", s.adaptive)
            .putBoolean("schedule", s.schedule)
            .putInt("dayStart", s.dayStart)
            .putInt("nightStart", s.nightStart)
            .putString("day", s.day.name)
            .putString("night", s.night.name)
            .apply()
    }
}

package com.perch.cam.detection

import com.perch.cam.data.VideoQuality

/** Row-major bits in the upright, unmirrored camera image. These are event filters, not redaction. */
internal object Zones {
    const val COLUMNS = 4
    const val ROWS = 3
    const val ALL = (1 shl (COLUMNS * ROWS)) - 1

    fun includes(mask: Int, x: Float, y: Float): Boolean {
        val col = (x * COLUMNS).toInt().coerceIn(0, COLUMNS - 1)
        val row = (y * ROWS).toInt().coerceIn(0, ROWS - 1)
        return mask and (1 shl (row * COLUMNS + col)) != 0
    }

    fun includesSensor(mask: Int, x: Float, y: Float, rotation: Int) = when (rotation) {
        90 -> includes(mask, 1 - y, x)
        180 -> includes(mask, 1 - x, 1 - y)
        270 -> includes(mask, y, 1 - x)
        else -> includes(mask, x, y)
    }
}

internal enum class PowerProfile(val label: String, val ceiling: VideoQuality) {
    NORMAL("Normal", VideoQuality.UHD),
    BALANCED("Balanced", VideoQuality.FHD),
    SAVER("Saver", VideoQuality.HD)
}

/** Local clock hours. The start is inclusive. Matching hours cover the whole day. */
internal fun withinHours(hour: Int, start: Int, end: Int): Boolean =
    if (start < end) hour in start until end else hour >= start || hour < end

internal data class DetectionSettings(
    val zones: Int = Zones.ALL,
    val limitGreetings: Boolean = false,
    val greetStart: Int = 8,
    val greetEnd: Int = 20,
    val adaptive: Boolean = true,
    val schedule: Boolean = false,
    val dayStart: Int = 7,
    val nightStart: Int = 22,
    val day: PowerProfile = PowerProfile.NORMAL,
    val night: PowerProfile = PowerProfile.SAVER
) {
    fun canGreet(hour: Int) = !limitGreetings || withinHours(hour, greetStart, greetEnd)

    fun profile(hour: Int, heat: PowerProfile): PowerProfile {
        val scheduled = when {
            !schedule -> PowerProfile.NORMAL
            withinHours(hour, dayStart, nightStart) -> day
            else -> night
        }
        return maxOf(scheduled, heat)
    }
}

/** Lower quality immediately. Require a stable cooler reading before restarting at higher quality. */
internal class HeatPolicy {
    private var current = PowerProfile.NORMAL
    private var coolingSince: Long? = null

    fun update(now: Long, reading: PowerProfile): PowerProfile {
        if (reading >= current) {
            current = reading
            coolingSince = null
        } else {
            val start = coolingSince ?: now
            coolingSince = start
            if (now - start >= 60_000L) {
                current = reading
                coolingSince = null
            }
        }
        return current
    }
}

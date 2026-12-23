package com.perch.cam.detection

/** A rectangle as fractions (0..1) of the upright picture. */
data class Box(val x: Float, val y: Float, val w: Float, val h: Float) {
    val right get() = x + w
    val bottom get() = y + h
    val area get() = w * h
    val centerX get() = x + w / 2
    val centerY get() = y + h / 2

    fun contains(px: Float, py: Float) = px in x..right && py in y..bottom

    fun intersects(o: Box) = x < o.right && o.x < right && y < o.bottom && o.y < bottom

    fun union(o: Box): Box {
        val l = minOf(x, o.x); val t = minOf(y, o.y)
        return Box(l, t, maxOf(right, o.right) - l, maxOf(bottom, o.bottom) - t)
    }

    /** Shared area divided by total area: 1 for the same box, 0 for boxes apart. */
    fun overlap(o: Box): Float {
        val w = minOf(right, o.right) - maxOf(x, o.x)
        val h = minOf(bottom, o.bottom) - maxOf(y, o.y)
        if (w <= 0 || h <= 0) return 0f
        val shared = w * h
        return shared / (area + o.area - shared)
    }

    /** Most of the smaller one of the two boxes lies in the other one. */
    fun covers(o: Box): Boolean {
        val w = minOf(right, o.right) - maxOf(x, o.x)
        val h = minOf(bottom, o.bottom) - maxOf(y, o.y)
        return w > 0 && h > 0 && w * h > 0.6f * minOf(area, o.area)
    }

    fun distance(o: Box): Float = kotlin.math.hypot(centerX - o.centerX, centerY - o.centerY)

    fun clipped(): Box {
        val l = x.coerceIn(0f, 1f); val t = y.coerceIn(0f, 1f)
        return Box(l, t, right.coerceIn(l, 1f) - l, bottom.coerceIn(t, 1f) - t)
    }

    companion object {
        /** Turns a box measured on the camera's sensor into one on the upright picture. */
        fun upright(sensor: Box, rotationDegrees: Int): Box = when (rotationDegrees) {
            90 -> Box(1 - sensor.bottom, sensor.x, sensor.h, sensor.w)
            180 -> Box(1 - sensor.right, 1 - sensor.bottom, sensor.w, sensor.h)
            270 -> Box(sensor.y, 1 - sensor.right, sensor.h, sensor.w)
            else -> sensor
        }
    }
}

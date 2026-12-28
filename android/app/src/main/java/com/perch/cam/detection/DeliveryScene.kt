package com.perch.cam.detection

import java.nio.ByteBuffer
import kotlin.math.abs

/** Small upright brightness measurements. Never keep a camera buffer after the frame closes. */
internal class DeliveryScene(private val cells: IntArray) {
    companion object {
        private const val SIDE = 16
        private const val WIDTH = SIDE * Zones.COLUMNS
        private const val HEIGHT = SIDE * Zones.ROWS

        fun sample(
            y: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int, rotation: Int
        ): DeliveryScene {
            val cells = IntArray(WIDTH * HEIGHT)
            for (i in cells.indices) {
                var sum = 0
                for (point in 0..3) {
                    val u = (i % WIDTH + 0.25f + (point and 1) * 0.5f) / WIDTH
                    val v = (i / WIDTH + 0.25f + (point shr 1) * 0.5f) / HEIGHT
                    val x = when (rotation) { 90 -> v; 180 -> 1 - u; 270 -> 1 - v; else -> u }
                    val sy = when (rotation) { 90 -> 1 - u; 180 -> 1 - v; 270 -> u; else -> v }
                    val offset = (sy * height).toInt() * rowStride + (x * width).toInt() * pixelStride
                    sum += y.get(offset).toInt() and 255
                }
                cells[i] = sum / 4
            }
            return DeliveryScene(cells)
        }

        fun area(zone: Int): Box {
            val bit = zone.countTrailingZeroBits()
            return Box((bit % Zones.COLUMNS).toFloat() / Zones.COLUMNS, (bit / Zones.COLUMNS).toFloat() / Zones.ROWS,
                1f / Zones.COLUMNS, 1f / Zones.ROWS)
        }
    }

    private fun start(zone: Int): Int {
        val bit = zone.countTrailingZeroBits()
        return ((bit / Zones.COLUMNS) * WIDTH + bit % Zones.COLUMNS) * SIDE
    }

    /** Compare with a fixed reference, so slow drift cannot accumulate unnoticed. */
    fun stableSince(before: DeliveryScene, zone: Int): Boolean {
        val origin = start(zone)
        var changes = 0
        for (row in 0 until SIDE) for (col in 0 until SIDE) {
            val i = origin + row * WIDTH + col
            if (abs(cells[i] - before.cells[i]) > 18 && ++changes > 3) return false
        }
        return true
    }

    /** Require a compact change with new edges. Reject broad light changes, removals and scattered noise. */
    fun hasNewObject(before: DeliveryScene, zone: Int): Boolean {
        val origin = start(zone)
        var outside = 0
        var count = 0
        var left = SIDE
        var right = -1
        var top = SIDE
        var bottom = -1
        var newEdges = 0
        var lostEdges = 0
        for (i in cells.indices) {
            val x = i % WIDTH - origin % WIDTH
            val y = i / WIDTH - origin / WIDTH
            val inside = x in 0 until SIDE && y in 0 until SIDE
            val diff = abs(cells[i] - before.cells[i])
            if (!inside) {
                if (diff > 20 && ++outside > 36) return false
                continue
            }
            if (diff >= 30) {
                count++
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
            }
            for (axis in 0..1) {
                if ((axis == 0 && x == 0) || (axis == 1 && y == 0)) continue
                val j = i - if (axis == 0) 1 else WIDTH
                val contrast = abs(cells[i] - cells[j]) - abs(before.cells[i] - before.cells[j])
                if (contrast >= 25) newEdges++
                if (contrast <= -25) lostEdges++
            }
        }
        val w = right - left + 1
        val h = bottom - top + 1
        return count in 10..96 && w in 3..13 && h in 3..13 &&
            count * 2 >= w * h && newEdges >= lostEdges + 6
    }
}

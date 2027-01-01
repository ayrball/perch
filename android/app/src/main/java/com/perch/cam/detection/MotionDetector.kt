package com.perch.cam.detection

import android.util.Log
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Finds what moves, cheaply enough to run several times a second on an old phone.
 *
 * Each frame is reduced to a small grid and compared with a slowly learned background, so slow
 * movement counts and something that stops moving becomes background. A change that hits the whole
 * picture (a lamp, a cloud, the camera's own exposure) is taken out first. Cells that always
 * flicker, such as leaves or a noisy night picture, need a bigger change. What is left must be a
 * connected area, seen twice in a row.
 */
class MotionDetector(
    @Volatile var sensitivity: Float = 0.70f // 0.0 (low) to 1.0 (high)
) {
    private val tag = "Perch:MotionDetector"

    // Fixed buffers: a camera running 24/7 should not allocate per frame.
    private val cells = IntArray(CELLS)
    private val background = FloatArray(CELLS)
    private val noise = FloatArray(CELLS)
    private val changed = BooleanArray(CELLS)
    private val stack = IntArray(CELLS)
    private val histogram = IntArray(511)
    @Volatile private var framesLearned = 0
    @Volatile private var startOver = false
    private var movingFrames = 0
    private var lastZones = Zones.ALL

    /** How bright the last frame was, 0..255, and its darkest and brightest parts. */
    @Volatile var brightness = Brightness(128, 0, 255)
        private set

    data class Brightness(val mean: Int, val dark: Int, val bright: Int)

    /** [region] covers everything that moved, as fractions of the frame it was given. */
    data class MotionResult(val hasMotion: Boolean, val changedPixelRatio: Float, val region: Box? = null)

    fun processYPlane(imageProxy: ImageProxy, zones: Int = Zones.ALL): MotionResult = try {
        val yPlane = imageProxy.planes[0]
        processLuminanceBuffer(yPlane.buffer, imageProxy.width, imageProxy.height, yPlane.rowStride, yPlane.pixelStride,
            zones, imageProxy.imageInfo.rotationDegrees)
    } catch (e: Exception) {
        Log.e(tag, "Error processing frame for motion", e)
        MotionResult(hasMotion = false, changedPixelRatio = 0f)
    }

    fun processLuminanceBuffer(buffer: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int,
                               zones: Int = Zones.ALL, rotation: Int = 0): MotionResult {
        sample(buffer, width, height, rowStride, pixelStride)
        if (startOver) {
            startOver = false
            framesLearned = 0
        }
        if (framesLearned == 0) {
            learnFromScratch()
            return NOTHING
        }
        framesLearned++

        val shift = wholePictureChange()
        // In the dark everything differs less, so less has to change. [noise] still guards against grain.
        val base = (34f - sensitivity * 22f) * (brightness.bright / 120f).coerceIn(0.3f, 1f)
        var changedCells = 0
        for (i in 0 until CELLS) {
            val diff = abs(cells[i] - background[i] - shift)
            changed[i] = diff > base + 3f * noise[i]
            if (changed[i]) changedCells++
        }
        val ratio = changedCells.toFloat() / CELLS
        if (ratio > WHOLE_PICTURE) {
            // Light that changed unevenly, or the phone was moved: this is a new scene.
            learnFromScratch()
            return MotionResult(false, ratio)
        }
        learn(shift)

        // Learn globally, then mask before joining areas. Two excluded objects must not form
        // one motion box spanning the watched area.
        if (zones != lastZones) {
            lastZones = zones
            movingFrames = 0
        }
        if (zones != Zones.ALL) {
            for (i in changed.indices) {
                if (!changed[i]) continue
                val x = (i % COLUMNS + 0.5f) / COLUMNS
                val y = (i / COLUMNS + 0.5f) / ROWS
                changed[i] = Zones.includesSensor(zones, x, y, rotation)
            }
        }

        val region = largeAreas(minCells = (40 - sensitivity * 34).toInt().coerceAtLeast(5))
        movingFrames = if (region != null && framesLearned > LEARN_FRAMES) movingFrames + 1 else 0
        return MotionResult(movingFrames >= 2, ratio, region)
    }

    /** Averages a few points per cell, which takes out most of the noise of a dark picture. */
    private fun sample(buffer: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int) {
        val cellW = width / COLUMNS
        val cellH = height / ROWS
        val limit = buffer.limit()
        val counts = IntArray(256)
        var sum = 0L
        for (row in 0 until ROWS) {
            for (col in 0 until COLUMNS) {
                var total = 0
                for (point in 0 until 4) {
                    val px = col * cellW + cellW * (1 + 2 * (point and 1)) / 4
                    val py = row * cellH + cellH * (1 + 2 * (point shr 1)) / 4
                    val index = py * rowStride + px * pixelStride
                    if (index < limit) total += buffer.get(index).toInt() and 0xFF
                }
                val value = total / 4
                cells[row * COLUMNS + col] = value
                counts[value]++
                sum += value
            }
        }
        brightness = Brightness((sum / CELLS).toInt(), percentile(counts, 0.02f), percentile(counts, 0.98f))
    }

    private fun percentile(counts: IntArray, part: Float): Int {
        var left = (CELLS * part).toInt()
        for (v in counts.indices) {
            left -= counts[v]
            if (left < 0) return v
        }
        return 255
    }

    private fun learnFromScratch() {
        for (i in 0 until CELLS) {
            background[i] = cells[i].toFloat()
            noise[i] = 2f
        }
        framesLearned = 1
        movingFrames = 0
    }

    /** The middle one of all changes: a person covers too little of the picture to move it. */
    private fun wholePictureChange(): Float {
        histogram.fill(0)
        for (i in 0 until CELLS) histogram[(cells[i] - background[i]).toInt().coerceIn(-255, 255) + 255]++
        var left = CELLS / 2
        for (i in histogram.indices) {
            left -= histogram[i]
            if (left <= 0) return (i - 255).toFloat()
        }
        return 0f
    }

    private fun learn(shift: Float) {
        val fast = framesLearned <= LEARN_FRAMES
        for (i in 0 until CELLS) {
            val diff = cells[i] - background[i]
            val rate = if (fast) 0.3f else if (changed[i]) 0.012f else 0.06f
            background[i] += diff * rate
            val local = abs(diff - shift)
            if (!changed[i]) noise[i] += (local - noise[i]) * 0.05f
            // A cell that changes on and off all the time slowly counts as restless.
            else noise[i] = (noise[i] + 0.03f).coerceAtMost(12f)
        }
    }

    /** Joins neighbouring changed cells; returns a box around every area that is big enough. */
    private fun largeAreas(minCells: Int): Box? {
        var minX = COLUMNS; var minY = ROWS; var maxX = -1; var maxY = -1
        for (start in 0 until CELLS) {
            if (!changed[start]) continue
            var size = 0
            var l = COLUMNS; var t = ROWS; var r = -1; var b = -1
            var top = 0
            stack[top++] = start
            changed[start] = false
            while (top > 0) {
                val cell = stack[--top]
                val cx = cell % COLUMNS
                val cy = cell / COLUMNS
                size++
                l = minOf(l, cx); r = maxOf(r, cx); t = minOf(t, cy); b = maxOf(b, cy)
                for (ny in maxOf(0, cy - 1)..minOf(ROWS - 1, cy + 1)) {
                    for (nx in maxOf(0, cx - 1)..minOf(COLUMNS - 1, cx + 1)) {
                        val n = ny * COLUMNS + nx
                        if (changed[n]) {
                            changed[n] = false
                            stack[top++] = n
                        }
                    }
                }
            }
            if (size >= minCells) {
                minX = minOf(minX, l); maxX = maxOf(maxX, r); minY = minOf(minY, t); maxY = maxOf(maxY, b)
            }
        }
        if (maxX < 0) return null
        return Box(
            minX.toFloat() / COLUMNS, minY.toFloat() / ROWS,
            (maxX - minX + 1f) / COLUMNS, (maxY - minY + 1f) / ROWS
        )
    }

    /** The camera, its light or its zoom changed: learn the scene again. */
    fun reset() {
        startOver = true // picked up by the analysis thread
    }

    private companion object {
        const val COLUMNS = 80
        const val ROWS = 45
        const val CELLS = COLUMNS * ROWS
        const val LEARN_FRAMES = 4
        const val WHOLE_PICTURE = 0.7f
        val NOTHING = MotionResult(hasMotion = false, changedPixelRatio = 0f)
    }
}

package com.perch.cam.detection

import com.perch.cam.streaming.YuvPlane
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class AnalysisSchedulerTest {

    /** Simulates [seconds] of a 30 fps camera and counts how often each step would run. */
    private fun run(
        seconds: Int,
        hot: Boolean = false,
        motionOn: Boolean = true,
        motionAt: (Long) -> Boolean = { false },
        facesAt: (Long) -> Int = { 0 }
    ): Pair<Int, Int> {
        val s = AnalysisScheduler()
        var motionChecks = 0
        var faceScans = 0
        for (frame in 0 until seconds * 30) {
            val now = 1_000_000L + frame * 33L
            if (motionOn && s.shouldCheckMotion(now, hot)) {
                motionChecks++
                s.onMotionResult(now, motionAt(now))
            }
            if (s.shouldScanFaces(now, hot, motionOn)) {
                faceScans++
                s.onFaceResult(now, facesAt(now))
            }
        }
        return motionChecks to faceScans
    }

    @Test
    fun anEmptyRoomGetsFewMotionChecksAndSlowFaceScans() {
        val (motion, faces) = run(seconds = 60)
        assertTrue("motion checks/min: $motion", motion in 440..490) // ~8/s instead of 30/s
        assertTrue("face scans/min: $faces", faces in 29..31)        // one every 2 s instead of 5/s
    }

    @Test
    fun motionWakesFullRateFaceScanningForAFewSeconds() {
        val (_, faces) = run(seconds = 10, motionAt = { it in 1_003_000L..1_003_200L })
        // ~5 idle scans in 10 s plus ~25 extra during the 5 s activity window after the motion.
        assertTrue("face scans: $faces", faces in 20..40)
    }

    @Test
    fun aFaceKeepsScanningAtFullRate() {
        val (_, faces) = run(seconds = 10, facesAt = { 1 })
        // 200 ms interval on 33 ms camera frames is one scan per 7 frames (231 ms): ~43 in 10 s.
        assertTrue("face scans: $faces", faces >= 40)
    }

    @Test
    fun withoutMotionDetectionFacesScanAtTheNormalRate() {
        val (_, faces) = run(seconds = 10, motionOn = false)
        assertTrue("face scans: $faces", faces >= 40)
    }

    @Test
    fun aHotPhoneDoesLessOfEverything() {
        val (coolMotion, coolFaces) = run(seconds = 60)
        val (hotMotion, hotFaces) = run(seconds = 60, hot = true)
        assertTrue(hotMotion < coolMotion / 2)
        assertTrue(hotFaces < coolFaces)
    }

    @Test
    fun activityWindowExpires() {
        val s = AnalysisScheduler(activityWindowMs = 5_000)
        s.onMotionResult(10_000, true)
        assertTrue(s.isActive(14_000))
        assertFalse(s.isActive(15_001))
    }
}

class Nv21Test {

    private fun plane(bytes: IntArray, rowStride: Int, pixelStride: Int) =
        YuvPlane(ByteBuffer.wrap(ByteArray(bytes.size) { bytes[it].toByte() }), rowStride, pixelStride)

    @Test
    fun interleavesChromaAsVuAndSkipsRowPadding() {
        // 4x2 image: Y rows padded to 6 bytes; chroma 2x1, planar (pixel stride 1).
        val y = plane(intArrayOf(1, 2, 3, 4, 0, 0, 5, 6, 7, 8, 0, 0), rowStride = 6, pixelStride = 1)
        val u = plane(intArrayOf(10, 11), rowStride = 2, pixelStride = 1)
        val v = plane(intArrayOf(20, 21), rowStride = 2, pixelStride = 1)

        val out = Nv21.fromPlanes(4, 2, y, u, v)

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 20, 10, 21, 11), out)
    }

    @Test
    fun handlesSemiPlanarChromaWithPixelStrideTwo() {
        val y = plane(intArrayOf(1, 2, 3, 4), rowStride = 2, pixelStride = 1)
        // Interleaved buffer as a camera exposes it: U plane starts at 0, V plane at 1.
        val interleaved = intArrayOf(10, 20)
        val u = plane(interleaved, rowStride = 2, pixelStride = 2)
        val v = YuvPlane(ByteBuffer.wrap(byteArrayOf(20)), rowStride = 2, pixelStride = 2)

        val out = Nv21.fromPlanes(2, 2, y, u, v)

        assertEquals(6, out.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 20, 10), out)
    }
}

class MotionDetectorBufferTest {

    private fun frame(luma: Int, w: Int = 160, h: Int = 120) =
        ByteBuffer.allocate(w * h).apply { repeat(w * h) { put(luma.toByte()) }; flip() }

    @Test
    fun comparesEachFrameWithTheOneJustBeforeItAcrossManyFrames() {
        val d = MotionDetector(sensitivity = 0.7f)
        assertFalse(d.processLuminanceBuffer(frame(20), 160, 120, 160, 1).hasMotion)  // baseline
        assertTrue(d.processLuminanceBuffer(frame(200), 160, 120, 160, 1).hasMotion)  // lights on
        assertFalse(d.processLuminanceBuffer(frame(200), 160, 120, 160, 1).hasMotion) // steady again
        assertFalse(d.processLuminanceBuffer(frame(200), 160, 120, 160, 1).hasMotion)
        assertTrue(d.processLuminanceBuffer(frame(20), 160, 120, 160, 1).hasMotion)   // lights off
    }
}

package com.perch.cam.detection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Random

class MotionDetectorTest {

    private val w = 320
    private val h = 180
    private val random = Random(7)

    /** A picture with some texture, [add] brighter, with noise and an optional block (x, y, size). */
    private fun frame(add: Int = 0, noise: Int = 0, block: Triple<Int, Int, Int>? = null): ByteBuffer {
        val b = ByteBuffer.allocate(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var v = 70 + (x / 40 + y / 40) % 3 * 20 + add
            if (noise > 0) v += random.nextInt(2 * noise + 1) - noise
            if (block != null && x in block.first until block.first + block.third && y in block.second until block.second + block.third) v = 200
            b.put(v.coerceIn(0, 255).toByte())
        }
        b.flip()
        return b
    }

    private fun MotionDetector.see(b: ByteBuffer) = processLuminanceBuffer(b, w, h, w, 1)
    private fun MotionDetector.settle(noise: Int = 0) = repeat(20) { assertFalse("frame $it", see(frame(noise = noise)).hasMotion) }

    @Test
    fun motionMustBeInsideAnUprightZoneTwice() {
        val d = MotionDetector().apply { settle() }
        // Sensor top left rotates to upright top right.
        fun sample(mask: Int) = d.processLuminanceBuffer(
            frame(block = Triple(12, 12, 32)), w, h, w, 1, zones = mask, rotation = 90
        )
        repeat(3) { assertFalse(sample(1).hasMotion) }
        assertFalse(sample(8).hasMotion)
        assertTrue(sample(8).hasMotion)
        assertFalse(sample(0).hasMotion)
    }

    @Test
    fun aStillSceneIsQuietEvenWithNoise() {
        MotionDetector().settle()
        MotionDetector(sensitivity = 0.9f).apply { settle(noise = 12); repeat(100) { assertFalse(see(frame(noise = 12)).hasMotion) } }
    }

    @Test
    fun somethingThatWalksThroughIsMotionAndTheRegionCoversIt() {
        val d = MotionDetector().apply { settle(noise = 6) }
        var found: Box? = null
        for (step in 0..5) {
            val r = d.see(frame(noise = 6, block = Triple(100 + step * 8, 60, 40)))
            if (r.hasMotion) found = r.region
        }
        assertNotNull(found)
        assertTrue("$found", found!!.contains(160f / w, 80f / h))
        assertTrue("only part of the picture: $found", found.area < 0.3f)
    }

    @Test
    fun oneOddFrameIsNotMotion() {
        val d = MotionDetector().apply { settle() }
        assertFalse(d.see(frame(block = Triple(100, 60, 40))).hasMotion)
        assertFalse(d.see(frame()).hasMotion)
        assertFalse(d.see(frame()).hasMotion)
    }

    @Test
    fun aLampOrACloudIsNotMotion() {
        val d = MotionDetector().apply { settle(noise = 4) }
        repeat(5) { assertFalse(d.see(frame(add = 60, noise = 4)).hasMotion) }
        repeat(5) { assertFalse(d.see(frame(noise = 4)).hasMotion) }
        repeat(60) { assertFalse(d.see(frame(add = it, noise = 4)).hasMotion) }
    }

    @Test
    fun aPersonIsStillSeenWhileTheLightChanges() {
        val d = MotionDetector().apply { settle() }
        d.see(frame(add = 40, block = Triple(100, 60, 40)))
        assertTrue(d.see(frame(add = 40, block = Triple(110, 60, 40))).hasMotion)
    }

    /** A night picture: everything between 4 and 20, with grain. */
    private fun night(block: Triple<Int, Int, Int>? = null): ByteBuffer {
        val b = ByteBuffer.allocate(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val v = if (block != null && x in block.first until block.first + block.third && y in block.second until block.second + block.third) 4
            else 14 + (x / 40 + y / 40) % 3 * 3
            b.put((v + random.nextInt(7) - 3).coerceIn(0, 255).toByte())
        }
        b.flip()
        return b
    }

    @Test
    fun aPersonInTheDarkIsMotionAndGrainIsNot() {
        val d = MotionDetector()
        repeat(200) { assertFalse("frame $it", d.see(night()).hasMotion) }
        d.see(night(Triple(100, 60, 40)))
        assertTrue(d.see(night(Triple(108, 60, 40))).hasMotion)
    }

    @Test
    fun aCarThatParksBecomesBackground() {
        val d = MotionDetector().apply { settle() }
        repeat(3) { d.see(frame(block = Triple(100, 60, 40))) }
        assertTrue(d.see(frame(block = Triple(100, 60, 40))).hasMotion)
        repeat(400) { d.see(frame(block = Triple(100, 60, 40))) } // 50 seconds
        assertFalse(d.see(frame(block = Triple(100, 60, 40))).hasMotion)
    }

    @Test
    fun sensitivityDecidesHowSmallAThingCounts() {
        fun sees(s: Float): Boolean {
            val d = MotionDetector(s).apply { settle() }
            d.see(frame(block = Triple(100, 60, 14)))
            return d.see(frame(block = Triple(100, 60, 14))).hasMotion
        }
        assertTrue(sees(0.9f))
        assertFalse(sees(0.1f))
    }

    @Test
    fun aResetLearnsTheNewScene() {
        val d = MotionDetector().apply { settle(); reset() }
        assertFalse(d.see(frame(block = Triple(100, 60, 60))).hasMotion)
        repeat(5) { assertFalse(d.see(frame(block = Triple(100, 60, 60))).hasMotion) }
    }

    @Test
    fun brightnessIsMeasured() {
        val d = MotionDetector()
        d.see(ByteBuffer.allocate(w * h).apply { repeat(w * h) { put(30) }; flip() })
        assertEquals(MotionDetector.Brightness(30, 30, 30), d.brightness)
    }
}

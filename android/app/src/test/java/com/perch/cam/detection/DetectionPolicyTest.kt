package com.perch.cam.detection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectionPolicyTest {
    @Test
    fun onlySelectedCentresCountIncludingImageEdges() {
        val corners = 1 or (1 shl 11)
        assertTrue(Zones.includes(corners, 0f, 0f))
        assertTrue(Zones.includes(corners, 1f, 1f))
        assertFalse(Zones.includes(corners, 0.25f, 0f))
        assertFalse(Zones.includes(corners, 0.5f, 0.5f))
        assertFalse(Zones.includes(0, 0f, 0f))
    }

    @Test
    fun sensorAndObjectCoordinatesAgreeForEveryRotation() {
        val box = Box(0.05f, 0.1f, 0.1f, 0.1f)
        for (rotation in listOf(0, 90, 180, 270)) {
            val upright = Box.upright(box, rotation)
            repeat(12) { bit ->
                val mask = 1 shl bit
                assertEquals(Zones.includes(mask, upright.centerX, upright.centerY),
                    Zones.includesSensor(mask, box.centerX, box.centerY, rotation))
            }
        }
    }

    @Test
    fun overnightGreetingsIncludeStartAndExcludeStop() {
        val s = DetectionSettings(limitGreetings = true, greetStart = 21, greetEnd = 6)
        assertTrue(s.canGreet(21))
        assertTrue(s.canGreet(0))
        assertFalse(s.canGreet(6))
        assertFalse(s.canGreet(20))
        assertTrue(s.copy(limitGreetings = false).canGreet(12))
        assertTrue(s.copy(greetEnd = 21).canGreet(12))
    }

    @Test
    fun clockAndHeatAlwaysUseTheLowerQuality() {
        val normal = PowerProfile.NORMAL
        val saver = PowerProfile.SAVER
        val s = DetectionSettings(schedule = true, dayStart = 7, nightStart = 20)
        assertEquals(normal, s.profile(7, normal))
        assertEquals(PowerProfile.BALANCED, s.profile(19, PowerProfile.BALANCED))
        assertEquals(saver, s.profile(20, PowerProfile.BALANCED))
        assertEquals(saver, s.profile(12, saver))
        assertEquals(normal, s.copy(schedule = false).profile(23, normal))
        assertEquals(normal, s.copy(dayStart = 20).profile(23, normal))
        assertEquals(normal, s.copy(dayStart = 22, nightStart = 6).profile(1, normal))
    }

    @Test
    fun reheatingRestartsTheRecoveryTimer() {
        val policy = HeatPolicy()
        val normal = PowerProfile.NORMAL
        val saver = PowerProfile.SAVER
        assertEquals(saver, policy.update(0, saver))
        assertEquals(saver, policy.update(1_000, normal))
        assertEquals(saver, policy.update(59_000, saver))
        assertEquals(saver, policy.update(60_000, normal))
        assertEquals(saver, policy.update(119_999, normal))
        assertEquals(normal, policy.update(120_000, normal))
    }
}

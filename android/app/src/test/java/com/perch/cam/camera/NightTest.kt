package com.perch.cam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NightPolicyTest {
    private val policy = NightPolicy()
    private var now = 0L
    private fun run(seconds: Int, mean: Int, exposureMs: Float?, iso: Int?, mode: NightMode = NightMode.AUTO): Boolean {
        var night = false
        repeat(seconds * 4) { now += 250; night = policy.update(now, mode, mean, exposureMs, iso) }
        return night
    }

    @Test
    fun aDarkRoomThatTheCameraBrightenedIsStillNight() {
        assertFalse(run(10, 110, 10f, 100))
        assertTrue(run(10, 100, 66f, 3200))
        assertTrue("dusk stays as it is", run(10, 100, 33f, 700))
        assertFalse(run(10, 110, 20f, 200))
    }

    @Test
    fun aShortChangeDoesNotCount() {
        run(10, 110, 10f, 100)
        assertFalse(run(3, 20, 66f, 3200))
        assertFalse(run(10, 110, 10f, 100))
    }

    @Test
    fun phonesThatDoNotReportExposureUseThePicture() {
        assertTrue(run(5, 20, null, null))
        assertTrue(run(10, 80, null, null))
        assertFalse(run(5, 130, null, null))
    }

    @Test
    fun anAlmostBlackPictureIsNightWhateverTheExposureSays() {
        assertTrue(run(5, 12, 10f, 200))
        assertTrue(run(10, 30, 10f, 100))
        assertFalse(run(5, 110, 10f, 100))
    }

    @Test
    fun aChoiceByHandWins() {
        assertTrue(run(1, 200, 1f, 100, NightMode.ON))
        assertFalse(run(10, 5, 100f, 6400, NightMode.OFF))
    }
}

class BrighteningTest {
    @Test
    fun aBrightPictureIsLeftAlone() = assertNull(Brightening.of(120, 0, 255))

    @Test
    fun aDarkPictureComesUpWithoutLosingItsOrder() {
        val b = Brightening.of(20, 4, 90)
        assertNotNull(b)
        val values = (0..255).map(b!!::luma)
        assertEquals(values.sorted(), values)
        assertTrue("middle ${b.luma(20)}", b.luma(20) in 70..130)
        assertEquals("black stays black", 0, b.luma(0))
        assertTrue(b.luma(90) in 200..255)
    }

    @Test
    fun colourFadesButGreyStaysGrey() {
        val b = Brightening.of(10, 0, 40)!!
        assertEquals(128, b.chroma[128].toInt() and 0xFF)
        assertTrue((b.chroma[200].toInt() and 0xFF) in 129..160)
    }
}

class LightPolicyTest {
    private val p = LightPolicy()

    @Test
    fun theLightFollowsAPersonAtNight() {
        assertNull("no person", p.update(0, true, true, false, false))
        assertEquals(true, p.update(1_000, true, true, true, false))
        assertNull(p.update(2_000, true, false, true, true)) // its own light makes the picture bright
        assertNull(p.update(15_000, true, false, false, true))
        assertEquals(false, p.update(23_000, true, false, false, true))
    }

    @Test
    fun aLightTurnedOnByHandIsNeverTurnedOff() {
        assertNull(p.update(0, true, true, true, true))
        assertNull(p.update(60_000, true, true, false, true))
    }

    @Test
    fun itNeedsNightAndTheSetting() {
        assertNull(p.update(0, true, false, true, false))
        assertNull(p.update(0, false, true, true, false))
    }
}

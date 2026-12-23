package com.perch.cam.detection

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
            if (s.shouldScan(now, hot, motionOn)) {
                faceScans++
                s.onPeople(now, facesAt(now))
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
    fun withoutMotionDetectionItLooksTwiceASecond() {
        val (_, faces) = run(seconds = 10, motionOn = false)
        assertTrue("face scans: $faces", faces in 15..20)
        val (_, withPerson) = run(seconds = 10, motionOn = false, facesAt = { 1 })
        assertTrue("with a person: $withPerson", withPerson >= 40)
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

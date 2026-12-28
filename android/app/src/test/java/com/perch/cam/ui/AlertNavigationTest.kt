package com.perch.cam.ui

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlertNavigationTest {
    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 3, 9)
    private val cameras = listOf("A", "B")
    private fun target(time: Long) = OpenCamera("B", true, time).dayTarget(cameras, today, zone)

    @Test fun localMidnightSelectsTheRightCameraAcrossDaylightSaving() {
        val midnight = today.atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals("B" to 0, target(midnight))
        assertEquals("B" to 1, target(midnight - 1))
        assertEquals("B" to 2, target(midnight - 86_400_000L))
    }

    @Test fun missingAndFutureTimesOpenToday() {
        assertEquals("B" to 0, target(0))
        assertEquals("B" to 0, target(today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()))
    }

    @Test fun liveAndRemovedCamerasDoNotChangeDay() {
        assertNull(OpenCamera("B", false).dayTarget(cameras, today, zone))
        assertNull(OpenCamera("C", true).dayTarget(cameras, today, zone))
    }
}

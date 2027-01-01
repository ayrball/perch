package com.perch.cam.ui

import com.perch.cam.viewer.CameraEvent
import com.perch.cam.viewer.ClipState
import com.perch.cam.viewer.Day
import com.perch.cam.viewer.EventKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ViewerModelTest {
    private val day = Day(LocalDate.of(2026, 11, 1), ZoneId.of("America/New_York"))

    private fun event(time: Long, kind: EventKind = EventKind.PERSON) =
        CameraEvent("a", time, kind, "", "", time, false, ClipState.NONE, null, 0L, false, null)

    @Test fun orderSurvivesRemovalAndAppendsNewCamerasOnce() {
        val ordered = cameraOrder(listOf("gone", "b", "b", "a"), listOf("a", "b", "c"))
        assertEquals(listOf("b", "a", "c"), ordered)
        assertEquals(listOf("b", "c", "a"), ordered.moveCamera("a", 1))
        assertEquals(listOf("a", "b", "c"), ordered.moveCamera("a", -1))
        assertEquals(ordered, ordered.moveCamera("b", -1))
        assertEquals(ordered, ordered.moveCamera("gone", 1))
    }

    @Test fun automaticLayoutRotatesAndManualLayoutRespectsCameraCount() {
        assertEquals(1, WallLayout.AUTO.columns(4, false))
        assertEquals(2, WallLayout.AUTO.columns(4, true))
        assertEquals(3, WallLayout.AUTO.columns(5, true))
        assertEquals(2, WallLayout.DENSE.columns(2, false))
        assertEquals(1, WallLayout.STACK.columns(5, true))
    }

    @Test fun timelineIncludesBothOccurrencesOfOneAmAndExcludesMidnightTomorrow() {
        val first = event(day.from + 3_600_000)
        val second = event(day.from + 7_200_000)
        val events = listOf(event(day.to), second, first, event(day.from), event(day.from - 1))
        val timeline = Timeline(day, events, 1, null)
        assertEquals(listOf(second, first), timeline.shown)
        assertEquals(2, timeline.hours[1].events)
        assertEquals(1, timeline.peak)
        assertEquals(mapOf(EventKind.PERSON to 3), timeline.counts)
    }

    @Test fun kindAndHourIntersectWithoutLosingDayTotalsOrSystemHistory() {
        val motion = event(day.from, EventKind.MOTION)
        val system = event(day.from + 1, EventKind.SYSTEM)
        val events = listOf(system, motion, event(day.to - 1))
        val timeline = Timeline(day, events, 0, EventKind.MOTION)
        assertEquals(listOf(motion), timeline.shown)
        assertEquals(2, timeline.counts.values.sum())
        assertEquals(1, timeline.hours.sumOf { it.events })
        assertEquals(events, Timeline(day, events, null, null).shown)
        assertTrue(Timeline(day, events, 0, EventKind.PERSON).shown.isEmpty())
        assertNull(Timeline(day, listOf(system), null, null).peak)
    }

    @Test fun draggingBeyondEdgesKeepsAValidHour() {
        assertEquals(0, hourAt(-0.02f))
        assertEquals(12, hourAt(0.5f))
        assertEquals(23, hourAt(1f))
        assertEquals(23, hourAt(1.2f))
    }

    @Test fun digestOnlyConnectsNearbyEventsAtOneCamera() {
        val parcel = event(500000, EventKind.MOTION).copy(title = "Possible delivery")
        fun describe(visitor: CameraEvent) = activityDigest(listOf(parcel, visitor), { "Hall" }, { "noon" })
        assertTrue(describe(event(400000)).contains("after a person"))
        assertFalse(describe(event(400000).copy(cameraId = "b")).contains("after a person"))
        assertFalse(describe(event(100000)).contains("after a person"))
        assertFalse(describe(event(510000)).contains("after a person"))
    }

    @Test fun historyRequiresExplicitAccess() {
        assertTrue(canReview("owner"))
        assertTrue(canReview("clips"))
        assertFalse(canReview("live"))
        assertFalse(canReview(null))
        assertFalse(canReview("unknown"))
    }
}

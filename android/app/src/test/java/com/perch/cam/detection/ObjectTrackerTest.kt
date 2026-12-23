package com.perch.cam.detection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObjectTrackerTest {
    private val all = Box(0f, 0f, 1f, 1f)
    private val tracker = ObjectTracker()
    private fun person(x: Float = 0.4f, kind: ObjectKind = ObjectKind.PERSON) = DetectedObject(kind, Box(x, 0.3f, 0.1f, 0.4f), 0.8f)
    private fun see(at: Long, vararg found: DetectedObject, motion: Box? = null, looked: Box = all) = tracker.onDetections(at, looked, found.toList(), motion)

    @Test
    fun aPersonCountsAfterTwoLooksAndSomeMovement() {
        see(0, person(), motion = person().box)
        assertTrue(tracker.current().isEmpty())
        see(200, person(0.42f), motion = person(0.42f).box)
        assertEquals(1, tracker.current().size)
        see(400, person(0.44f)) // standing still now
        assertEquals("still the same person", 1, tracker.current().size)
    }

    @Test
    fun aParkedCarNeverCounts() {
        repeat(50) { see(it * 200L, person(kind = ObjectKind.VEHICLE)) }
        assertTrue(tracker.current().isEmpty())
        see(10_100, person(kind = ObjectKind.VEHICLE), motion = Box(0.8f, 0f, 0.1f, 0.1f)) // something else moved
        assertTrue(tracker.current().isEmpty())
    }

    @Test
    fun twoPeopleAreTwo() {
        repeat(2) { see(it * 200L, person(0.1f), person(0.7f), motion = all) }
        assertEquals(2, tracker.current().size)
    }

    @Test
    fun somebodyWhoLeftIsForgotten() {
        repeat(2) { see(it * 200L, person(), motion = all) }
        see(2_000)
        assertEquals("missed for a moment", 1, tracker.current().size)
        see(3_000)
        assertTrue(tracker.current().isEmpty())
    }

    @Test
    fun halfABodyAndTheWholeBodyAreOnePerson() {
        val half = DetectedObject(ObjectKind.PERSON, Box(0.4f, 0.3f, 0.1f, 0.12f), 0.7f)
        repeat(2) { see(it * 200L, person(), half, motion = all) }
        assertEquals(1, tracker.current().size)
    }

    @Test
    fun aGroupThatWalksKeepsItsSize() {
        for (step in 0..40) {
            val x = 0.05f + step * 0.015f
            see(step * 200L, person(x), person(x + 0.13f), person(x + 0.26f), motion = all)
            if (step > 0) assertEquals("step $step", 3, tracker.current().size)
        }
    }

    @Test
    fun afterSeveralLooksWithoutThemSomebodyIsGoneSooner() {
        repeat(2) { see(it * 200L, person(), motion = all) }
        for (t in 400L..1_400L step 200) see(t)
        assertTrue(tracker.current().isEmpty())
    }

    @Test
    fun lookingElsewhereSaysNothingAboutAPerson() {
        repeat(2) { see(it * 200L, person(), motion = all) }
        see(4_000, looked = Box(0.7f, 0f, 0.3f, 1f))
        assertEquals(1, tracker.current().size)
        see(7_000, looked = Box(0.7f, 0f, 0.3f, 1f))
        assertTrue("but not for ever", tracker.current().isEmpty())
    }

    @Test
    fun onlyUsefulLabelsAreKept() {
        assertEquals(ObjectKind.PET, ObjectKind.of("dog"))
        assertEquals(ObjectKind.VEHICLE, ObjectKind.of("truck"))
        assertNull(ObjectKind.of("potted plant"))
    }
}

class RegionPickerTest {
    private val wide = 16f / 9f

    @Test
    fun withoutInterestTwoSquaresCoverThePicture() {
        for (aspect in listOf(wide, 1 / wide, 4f / 3f)) {
            val p = RegionPicker()
            val a = p.next(null, null, aspect)
            val b = p.next(null, null, aspect)
            val both = a.union(b)
            assertEquals("$aspect", 1f, both.w, 0.001f)
            assertEquals("$aspect", 1f, both.h, 0.001f)
            assertEquals("square in pixels", a.w * aspect, a.h, 0.001f)
        }
    }

    @Test
    fun itLooksCloselyAtWhatMoved() {
        for (aspect in listOf(wide, 1 / wide)) {
            val motion = Box(0.8f, 0.6f, 0.05f, 0.1f)
            val r = RegionPicker().next(motion, null, aspect)
            assertTrue("$r", r.contains(motion.centerX, motion.centerY) && r.union(motion).area - r.area < 0.001f)
            assertEquals("square in pixels", r.w * aspect, r.h, 0.001f)
            assertTrue("closer than the whole picture", r.w < 0.6f)
            assertTrue("inside the picture", r.x >= 0 && r.y >= 0 && r.right <= 1.001f && r.bottom <= 1.001f)
        }
    }

    @Test
    fun duringMotionItStillLooksAtTheWholePictureSometimes() {
        val p = RegionPicker()
        val looks = List(16) { p.next(Box(0.5f, 0.5f, 0.05f, 0.05f), null, wide) }
        assertEquals(4, looks.count { it.h == 1f })
        assertEquals(2, looks.filter { it.h == 1f }.map { it.x }.distinct().size)
    }
}

class BoxTest {
    @Test
    fun boxesTurnWithThePicture() {
        val b = Box(0.1f, 0.2f, 0.3f, 0.4f)
        fun same(e: Box, a: Box) { assertEquals(e.x, a.x, 1e-4f); assertEquals(e.y, a.y, 1e-4f); assertEquals(e.w, a.w, 1e-4f); assertEquals(e.h, a.h, 1e-4f) }
        same(b, Box.upright(b, 0))
        same(Box(0.4f, 0.1f, 0.4f, 0.3f), Box.upright(b, 90))
        same(Box(0.6f, 0.4f, 0.3f, 0.4f), Box.upright(b, 180))
        same(Box(0.2f, 0.6f, 0.4f, 0.3f), Box.upright(b, 270))
    }
}

class OccurrenceTest {
    @Test
    fun aVisitIsOneNewEventAndThenOngoingOnes() {
        val o = Occurrence()
        val events = (0..300).associate { s -> s to o.seen(1_000_000L + s * 1000L) }.filterValues { it != null }
        assertEquals(mapOf(0 to Occurrence.Event.NEW, 120 to Occurrence.Event.ONGOING, 240 to Occurrence.Event.ONGOING), events)
    }

    @Test
    fun comingBackLaterIsNew() {
        val o = Occurrence()
        o.seen(1_000_000)
        assertNull("just a moment", o.seen(1_020_000))
        assertEquals(Occurrence.Event.ONGOING, o.seen(1_055_000))
        assertEquals(Occurrence.Event.NEW, o.seen(1_120_000))
    }
}

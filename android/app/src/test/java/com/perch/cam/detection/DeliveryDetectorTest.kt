package com.perch.cam.detection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class DeliveryDetectorTest {
    private val detector = DeliveryDetector()
    private val whole = Box(0f, 0f, 1f, 1f)
    private val person = DetectedObject(ObjectKind.PERSON, Box(0.04f, 0.05f, 0.2f, 0.52f), 0.9f)
    private val empty = picture()
    private val parcel = picture(4..9, 6..10)

    // Each measurement uses four pixels. Padding and a pixel stride of two expose indexing errors.
    private fun picture(
        xs: IntRange = IntRange.EMPTY, ys: IntRange = IntRange.EMPTY, background: Int = 80,
        rotation: Int = 0
    ): DeliveryScene {
        val stride = 264
        val buffer = ByteBuffer.allocate(stride * 96)
        for (y in 0 until 96) for (x in 0 until 128) {
            val value = if (x / 2 in xs && y / 2 in ys) 165 else background
            buffer.put(y * stride + x * 2, value.toByte())
        }
        return DeliveryScene.sample(buffer, 128, 96, stride, 2, rotation)
    }

    private fun see(
        seconds: Int, scene: DeliveryScene, found: List<DetectedObject> = emptyList(),
        tracked: List<DetectedObject> = found, zone: Int = 1, crop: Box = whole
    ) = detector.observe(seconds * 1000L, zone, scene, crop, found, tracked)

    private fun visit(before: DeliveryScene = empty) {
        for (t in 0..8 step 2) assertFalse(see(t, before))
        assertFalse(see(9, parcel, listOf(person), emptyList()))
        assertFalse(see(10, parcel, listOf(person)))
    }

    @Test
    fun waitsForDepartureAndTwentySecondsThenSuppressesDuplicates() {
        visit()
        for (t in 11..15) assertFalse(see(t, parcel, tracked = listOf(person)))
        assertEquals(listOf(36), (16..50).filter { see(it, parcel) })
        for (t in 51..60) assertFalse(see(t, empty))
        assertFalse(see(61, parcel, listOf(person)))
        for (t in 62..90) assertFalse(see(t, parcel))
        for (t in 336..346) assertFalse(see(t, empty))
        assertFalse(see(347, parcel, listOf(person)))
        assertEquals(listOf(368), (348..375).filter { see(it, parcel) })
    }

    @Test
    fun ignoresAnObjectThatAppearsLongAfterDeparture() {
        visit()
        for (t in 11..21) assertFalse(see(t, empty))
        for (t in 22..52) assertFalse(see(t, parcel))
    }

    @Test
    fun acceptsSlowScansAndSmallExposureNoise() {
        visit()
        val noisy = picture(4..9, 6..10, background = 85)
        for (t in 14..30 step 4) assertFalse(see(t, if (t == 14) parcel else noisy))
        assertTrue(see(34, noisy))
    }

    @Test
    fun sensorRotationMovesTheObjectToTheCorrectCell() {
        for ((rotation, zone) in listOf(0 to 1, 90 to 8, 180 to 2048, 270 to 256)) {
            val frame = picture(4..9, 6..10, rotation = rotation)
            assertTrue(frame.hasNewObject(empty, zone))
            assertFalse(frame.hasNewObject(empty, 2))
        }
    }

    @Test
    fun ignoresRemovalLightingChangesSmallNoiseAndOtherZones() {
        assertFalse(empty.hasNewObject(parcel, 1))
        assertFalse(parcel.hasNewObject(parcel, 1))
        assertFalse(picture(4..9, 6..10, 120).hasNewObject(empty, 1))
        assertFalse(picture(4..5, 4..5).hasNewObject(empty, 1))
        assertFalse(picture(0..15, 0..15).hasNewObject(empty, 1))
        assertFalse(picture(20..25, 6..10).hasNewObject(empty, 1))
    }

    @Test
    fun needsAQuietBaselineAndAFreshNearbyConfirmedVisitor() {
        assertFalse(see(0, empty, listOf(person)))
        for (t in 1..12) assertFalse(see(t, empty))
        assertFalse(see(13, empty, listOf(person), emptyList()))
        assertFalse(see(14, empty, tracked = listOf(person)))
        assertFalse(see(15, empty, listOf(person.copy(box = Box(0.8f, 0.4f, 0.1f, 0.4f)))))
        for (t in 16..50) assertFalse(see(t, parcel))
    }

    @Test
    fun movingObjectOrPetCancelsTheVisit() {
        visit()
        for (t in 11..20) assertFalse(see(t, parcel))
        for (t in 21..55) assertFalse("Moving object caused alert at second $t", see(t, picture(6..11, 6..10)))
        detector.reset()
        visit()
        assertFalse(see(11, parcel))
        assertFalse(see(12, parcel, tracked = listOf(person.copy(kind = ObjectKind.PET))))
        for (t in 13..45) assertFalse("Tracked pet caused alert at second $t", see(t, parcel))
    }

    @Test
    fun petInZoneCancelsVisitEvenWhenTheShapeStays() {
        visit()
        assertFalse(see(11, parcel, listOf(person.copy(kind = ObjectKind.PET))))
        for (t in 12..45) assertFalse("Pet caused alert at second $t", see(t, parcel))
    }

    @Test
    fun staleFramesMasksAndUnobservedZonesCannotConfirmDelivery() {
        visit()
        for (t in 11..35) assertFalse(see(t, parcel, crop = Box(0.5f, 0f, 0.5f, 1f)))
        for (t in 43..70) assertFalse(see(t, parcel))
        detector.reset()
        visit()
        assertFalse(see(11, parcel))
        assertFalse(see(12, parcel, zone = 0))
        for (t in 13..45) assertFalse(see(t, parcel))
    }
}

package com.perch.cam.detection

/** Detection thread only. All times are monotonic frame times, never wall clock times. */
internal class DeliveryDetector {
    private var zone = 0
    private var lastFrame = -1L
    private var baseline: DeliveryScene? = null
    private var learningSince = 0L
    private var lastQuiet = 0L
    private var visitStarted = -1L
    private var lastPerson = -1L
    private var candidate: DeliveryScene? = null
    private var stationarySince = 0L
    private var clearLooks = 0
    private var cooldownUntil = 0L

    fun reset() {
        baseline = null
        visitStarted = -1L
        candidate = null
        lastFrame = -1L
    }

    fun observe(
        now: Long, selected: Int, scene: DeliveryScene, looked: Box,
        found: List<DetectedObject>, confirmed: List<DetectedObject>
    ): Boolean {
        if (zone != selected || now - lastFrame > 6_000 || now <= lastFrame) reset()
        zone = selected
        lastFrame = now
        if (zone == 0 || now < cooldownUntil) return false
        val area = DeliveryScene.area(zone)
        val nearby = Box(area.x - 0.05f, area.y - 0.05f, area.w + 0.1f, area.h + 0.1f)
        val visitor = confirmed.any { it.kind == ObjectKind.PERSON && it in found && nearby.intersects(it.box) }
        // A pet or vehicle in the drop site makes this visit ambiguous.
        if (found.any { it.kind != ObjectKind.PERSON && area.intersects(it.box) } ||
            confirmed.any { it.kind != ObjectKind.PERSON && area.intersects(it.box) }
        ) {
            reset()
            return false
        }
        val occupied = found.any { it.kind == ObjectKind.PERSON } || confirmed.any { it.kind == ObjectKind.PERSON }
        val before = baseline
        if (visitStarted < 0) {
            // Freeze the last quiet reference through the first few unconfirmed sightings.
            if (visitor && before != null && lastQuiet - learningSince >= 8_000 && now - lastQuiet <= 8_000) {
                visitStarted = now
                lastPerson = now
            } else if (occupied) {
                if (now - lastQuiet > 8_000) reset()
            } else if (before == null || now - lastQuiet > 8_000 || !scene.stableSince(before, zone)) {
                baseline = scene
                learningSince = now
                lastQuiet = now
            } else {
                lastQuiet = now
            }
            return false
        }

        if (before == null || now - visitStarted > 120_000) {
            reset()
            return false
        }
        if (occupied) {
            candidate = null
            lastPerson = now
            return false
        }
        val reference = candidate
        if (reference == null) {
            // A change appearing long after departure is unrelated to this visit.
            if (now - lastPerson > 8_000) reset()
            else if (scene.hasNewObject(before, zone)) {
                candidate = scene
                stationarySince = now
                clearLooks = 0
            }
            return false
        }
        if (!scene.stableSince(reference, zone) || !scene.hasNewObject(before, zone)) {
            reset()
            return false
        }
        // A crop elsewhere in the picture cannot confirm that the drop site is clear.
        if (!looked.contains(area.centerX, area.centerY)) return false
        clearLooks++
        if (now - stationarySince < 20_000 || clearLooks < 2) return false
        reset()
        cooldownUntil = now + 300_000
        return true
    }
}

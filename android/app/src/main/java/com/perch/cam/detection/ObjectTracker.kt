package com.perch.cam.detection

enum class ObjectKind(val wire: String) {
    PERSON("person"), PET("pet"), VEHICLE("vehicle");

    companion object {
        private val ANIMALS = setOf("cat", "dog", "bird", "horse", "sheep", "cow", "bear")
        private val VEHICLES = setOf("bicycle", "car", "motorcycle", "bus", "truck")

        /** Null for the many things a security camera does not care about. */
        fun of(label: String): ObjectKind? = when (label) {
            "person" -> PERSON
            in ANIMALS -> PET
            in VEHICLES -> VEHICLE
            else -> null
        }
    }
}

data class DetectedObject(val kind: ObjectKind, val box: Box, val score: Float)

/**
 * Follows objects from one look to the next. An object only counts after it was seen twice and
 * something moved where it is: this keeps out a parked car, and a coat that looks like a person.
 * Not thread-safe.
 */
class ObjectTracker {
    private class Track(var seen: DetectedObject, var lastSeenMs: Long, var hits: Int, var moved: Boolean, var misses: Int = 0)

    private val tracks = mutableListOf<Track>()

    /** [looked] is the part of the picture that was checked; objects elsewhere may still be there. */
    fun onDetections(nowMs: Long, looked: Box, found: List<DetectedObject>, motion: Box?) {
        val free = tracks.toMutableList()
        for (o in found.sortedByDescending { it.score }) {
            val match = free.filter { it.seen.kind == o.kind && near(it.seen.box, o.box) }
                .maxByOrNull { it.seen.box.overlap(o.box) - it.seen.box.distance(o.box) }
            val track = match?.also {
                free.remove(it)
                it.seen = o; it.lastSeenMs = nowMs; it.hits++; it.misses = 0
            } ?: Track(o, nowMs, 1, false).also { tracks.add(it) }
            if (motion != null && motion.intersects(o.box)) track.moved = true
        }
        tracks.removeAll { t ->
            val age = nowMs - t.lastSeenMs
            val missed = age > 0 && looked.contains(t.seen.box.centerX, t.seen.box.centerY)
            if (missed) t.misses++
            age > KEEP_MS || (missed && (age > MISSED_MS || (t.misses >= MISSED_LOOKS && age > MISSED_LOOKS_MS)))
        }
    }

    /** What is in view now. */
    fun current(): List<DetectedObject> {
        val sure = tracks.filter { it.hits >= 2 && it.moved }.sortedWith(compareByDescending<Track> { it.lastSeenMs }.thenByDescending { it.seen.box.area })
        // Half a body at the edge of a close look and the whole body later are one person.
        return sure.filterIndexed { i, t -> sure.take(i).none { it.seen.kind == t.seen.kind && it.seen.box.covers(t.seen.box) } }.map { it.seen }
    }

    /** Where to look again, even when nothing moves. */
    fun lastPerson(): Box? = tracks.filter { it.seen.kind == ObjectKind.PERSON }.map { it.seen.box }.reduceOrNull(Box::union)

    fun clear() = tracks.clear()

    private fun near(a: Box, b: Box): Boolean {
        if (a.overlap(b) > 0.15f) return true
        val reachX = maxOf(a.w, b.w)
        val reachY = maxOf(a.h, b.h)
        return kotlin.math.abs(a.centerX - b.centerX) < reachX && kotlin.math.abs(a.centerY - b.centerY) < reachY * 0.6f
    }

    private companion object {
        /** A person who turns or bends is easily missed for a moment. */
        const val MISSED_MS = 2_500L
        const val MISSED_LOOKS = 4
        const val MISSED_LOOKS_MS = 1_000L
        const val KEEP_MS = 6_000L
    }
}

/**
 * Picks the square part of the picture that is checked for objects. The detector sees a small
 * picture, so a person far away is only found by looking closely at where something moved.
 */
class RegionPicker {
    private var tile = 0

    /** [aspect] is width divided by height of the picture. The answer is square in pixels. */
    fun next(motion: Box?, person: Box?, aspect: Float): Box {
        val interest = listOfNotNull(motion, person).reduceOrNull(Box::union)
        // Even while something moves, every fourth look goes to the whole picture.
        tile++
        if (interest == null || tile % 4 == 0) return wide(tile / (if (interest == null) 1 else 4), aspect)
        val shortSide = minOf(1f, 1f / aspect) // height of the picture when its width is 1, or 1
        val scaleX = if (aspect >= 1f) 1f else aspect
        // Sizes below are fractions of the long side.
        val w = interest.w * scaleX
        val h = interest.h * (if (aspect >= 1f) shortSide else 1f)
        val side = (maxOf(w, h) * 1.5f).coerceAtLeast(MIN_SIDE)
        val fw = side / scaleX
        val fh = side / (if (aspect >= 1f) shortSide else 1f)
        val x = if (fw >= 1f) (1f - fw) / 2 else (interest.centerX - fw / 2).coerceIn(0f, 1f - fw)
        val y = if (fh >= 1f) (1f - fh) / 2 else (interest.centerY - fh / 2).coerceIn(0f, 1f - fh)
        return Box(x, y, fw, fh)
    }

    /** Two overlapping squares cover a 16:9 picture; they take turns. */
    private fun wide(turn: Int, aspect: Float): Box {
        val second = turn % 2 == 1
        return if (aspect >= 1f) {
            val w = 1f / aspect
            Box(if (second) 1f - w else 0f, 0f, w, 1f)
        } else {
            Box(0f, if (second) 1f - aspect else 0f, 1f, aspect)
        }
    }

    private companion object {
        const val MIN_SIDE = 0.28f
    }
}

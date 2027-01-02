package com.perch.cam.data

/**
 * Recording quality. The label is what is stored in settings, sent by the control API and shown
 * in the UI, so the strings live in exactly one place.
 */
enum class VideoQuality(val label: String, val bitrateBps: Int) {
    // The encoder default is ~12 Mbps at 1080p (90 MB/min on a Pixel 10a): far more than a fixed
    // security camera needs, so each quality carries an explicit target.
    HD("720p", 3_000_000),
    FHD("1080p", 6_000_000),
    QHD("1440p", 11_000_000),
    UHD("4K", 20_000_000);

    /** Bytes one recording segment of [minutes] at this quality takes on disk (video only, approx). */
    fun bytesPerSegment(minutes: Int): Long = bitrateBps / 8L * maxSegmentSeconds(minutes)

    /** This quality and every lower one, best first: what to try when the phone cannot do it. */
    fun orLower(): List<VideoQuality> = entries.filter { it <= this }.sortedDescending()

    /** Longest file in seconds. A 4K file stays small enough to play in a browser. */
    fun maxSegmentSeconds(minutes: Int): Long = if (this == UHD) 60L else minutes.coerceAtLeast(1) * 60L

    companion object {
        val DEFAULT = FHD
        val labels: List<String> = entries.map { it.label }

        /** What a [width] x [height] picture is, in either orientation. Anything under 1080p counts as 720p. */
        fun ofSize(width: Int, height: Int): VideoQuality {
            val shortSide = minOf(width, height)
            return when {
                shortSide >= 2160 -> UHD
                shortSide >= 1440 -> QHD
                shortSide >= 1080 -> FHD
                else -> HD
            }
        }

        /**
         * What to ask the camera for, in order, to get [wanted] or the best below it.
         *
         * Every step but the last names one exact quality. With a fallback in the same request,
         * CameraX takes a lower quality at once, and never tries sharing one camera stream between
         * the screen and the recording, which is what gives some phones their 1080p. The last
         * step takes anything, for a phone that offers none of the exact ones.
         */
        fun bindSteps(wanted: VideoQuality, supported: List<VideoQuality>): List<BindStep> {
            val lower = wanted.orLower()
            return lower.filter { it in supported }.map { BindStep(it, exact = true) } + BindStep(lower.last(), exact = false)
        }

        fun parseOrNull(label: String?): VideoQuality? = entries.firstOrNull { it.label == label }

        /** Unknown or missing labels (older builds, hand-edited prefs) fall back to the default. */
        fun fromLabel(label: String?): VideoQuality = parseOrNull(label) ?: DEFAULT
    }
}

/** One request to the camera: this quality only, or this one and whatever else the phone has. */
data class BindStep(val quality: VideoQuality, val exact: Boolean)

/** `valueOf` that never throws: an unknown name stored by a newer or older build maps to [default]. */
inline fun <reified E : Enum<E>> enumOrDefault(name: String?, default: E): E =
    enumValues<E>().firstOrNull { it.name == name } ?: default

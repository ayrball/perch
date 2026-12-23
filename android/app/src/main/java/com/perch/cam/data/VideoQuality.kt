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
    fun bytesPerSegment(minutes: Int): Long = bitrateBps / 8L * 60L * minutes.coerceAtLeast(1)

    /** This quality and every lower one, best first: what to try when the phone cannot do it. */
    fun orLower(): List<VideoQuality> = entries.filter { it <= this }.sortedDescending()

    /** Longest file in seconds. A 4K file stays small enough to play in a browser. */
    fun maxSegmentSeconds(minutes: Int): Long = (minutes * 60L).let { if (this == UHD) minOf(it, 60L) else it }

    companion object {
        val DEFAULT = FHD
        val labels: List<String> = entries.map { it.label }

        fun parseOrNull(label: String?): VideoQuality? = entries.firstOrNull { it.label == label }

        /** Unknown or missing labels (older builds, hand-edited prefs) fall back to the default. */
        fun fromLabel(label: String?): VideoQuality = parseOrNull(label) ?: DEFAULT
    }
}

/** `valueOf` that never throws: an unknown name stored by a newer or older build maps to [default]. */
inline fun <reified E : Enum<E>> enumOrDefault(name: String?, default: E): E =
    enumValues<E>().firstOrNull { it.name == name } ?: default

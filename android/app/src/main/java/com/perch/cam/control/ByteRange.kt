package com.perch.cam.control

/** One inclusive byte range of a file. Players use these to seek without loading a whole clip. */
data class ByteRange(val first: Long, val last: Long) {
    val length: Long get() = last - first + 1

    sealed interface Parsed {
        /** No usable Range header: send everything, as the HTTP standard asks. */
        object Whole : Parsed
        data class Part(val range: ByteRange) : Parsed
        object Unsatisfiable : Parsed
    }

    companion object {
        private val SINGLE = Regex("""bytes=(\d{0,18})-(\d{0,18})""")

        fun parse(header: String?, size: Long): Parsed {
            val match = header?.trim()?.let(SINGLE::matchEntire) ?: return Parsed.Whole
            val (from, to) = match.destructured
            return when {
                from.isEmpty() && to.isEmpty() -> Parsed.Whole
                from.isEmpty() -> {
                    val suffix = to.toLong()
                    if (suffix == 0L) Parsed.Unsatisfiable
                    else Parsed.Part(ByteRange((size - suffix).coerceAtLeast(0), size - 1))
                }
                else -> {
                    val first = from.toLong()
                    val last = if (to.isEmpty()) size - 1 else to.toLong().coerceAtMost(size - 1)
                    when {
                        first >= size -> Parsed.Unsatisfiable
                        to.isNotEmpty() && to.toLong() < first -> Parsed.Whole
                        else -> Parsed.Part(ByteRange(first, last))
                    }
                }
            }
        }
    }
}

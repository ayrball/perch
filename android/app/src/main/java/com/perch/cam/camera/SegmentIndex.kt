package com.perch.cam.camera

import kotlinx.coroutines.CancellationException

private val retryDelaysMs = longArrayOf(1_000L, 3_000L, 10_000L)

internal suspend fun indexSegment(
    insert: suspend () -> Long,
    known: suspend () -> Boolean,
    delay: suspend (Long) -> Unit
): Boolean {
    // A failed insert can mean the row committed but the subsequent refresh failed.
    suspend fun tryInsert(): Boolean =
        (attempt(insert) ?: 0L) > 0L || attempt(known) == true

    if (tryInsert()) return true
    for (waitMs in retryDelaysMs) {
        delay(waitMs)
        // Another writer may have indexed the file during the wait.
        when (attempt(known)) {
            true -> return true
            false -> if (tryInsert()) return true
            null -> continue
        }
    }
    return false
}

// A failed lookup leaves the result unknown. Only an explicit false permits a retry.
private suspend fun <T : Any> attempt(action: suspend () -> T): T? = try {
    action()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

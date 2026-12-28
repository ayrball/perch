package com.perch.cam.viewer

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

/** Count transitions so even a fast A -> B -> A invalidates the old connection. */
internal class AlertNetwork<T : Any>(initial: T?) {
    private var current = initial
    private val revisions = MutableStateFlow(0L)
    val changes = revisions.asStateFlow()
    val generation: Long get() = changes.value

    @Synchronized
    fun available(network: T) {
        if (current == network) return
        current = network
        revisions.value++
    }

    @Synchronized
    fun lost(network: T) {
        if (current != network) return
        current = null
        revisions.value++
    }

    suspend fun watch(expected: Long, stream: suspend () -> Unit): Unit = coroutineScope {
        if (generation != expected) return@coroutineScope
        val change = async { changes.first { it != expected } }
        val connection = async { if (generation == expected) stream() }
        // The scope waits for both children, including the stream's cancellation cleanup.
        select<Unit> {
            connection.onAwait { change.cancel() }
            change.onAwait { connection.cancel() }
        }
    }
}

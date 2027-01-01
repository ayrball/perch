package com.perch.cam.detection

import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertCancellationTest {
    @Test fun insertCancellationPropagates() = runBlocking {
        val cancellation = CancellationException("released")
        val failure = runCatching {
            AlertManager.saveAlert({ throw cancellation }) { error("Unexpected delivery") }
        }.exceptionOrNull()
        assertSame(cancellation, failure)
    }

    @Test fun cancellationDuringInsertStopsDeliveryEvenWhenInsertReturnsAnId() = runBlocking {
        var insertReturned = false
        var reachedDelivery = false
        launch {
            AlertManager.saveAlert({
                cancel()
                insertReturned = true
                42L
            }) { reachedDelivery = true }
        }.join()
        assertTrue(insertReturned)
        assertFalse(reachedDelivery)
    }

    private val event = AlertEvent(type = AlertType.MOTION, title = "Motion", description = "")

    @Test fun cancellationWhileWaitingForMutexSkipsInsertAndAnnouncement() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        val announced = mutableListOf<String>()
        val saver = AlertManager.AlertSaver({
            inserted.add(it.title)
            release.await()
            inserted.size.toLong()
        }) { announced.add(it.title) }

        // Start each job immediately, up to its first suspension.
        val first = launch(start = CoroutineStart.UNDISPATCHED) { saver.save(event) }
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            saver.save(event.copy(title = "Cancelled"))
        }
        waiting.cancelAndJoin()
        release.complete(Unit)
        first.join()
        saver.save(event.copy(title = "Next"))
        assertEquals(listOf(event.title, "Next"), inserted)
        assertEquals(inserted, announced)
    }

    @Test fun burstAnnouncesEveryIdBeforeTheNextInsert() = runBlocking {
        val announced = mutableListOf<Long>()
        var lastId = 0L
        val saver = AlertManager.AlertSaver({
            val id = ++lastId
            // Let competing saves run after the database assigns the first ID.
            if (id == 1L) yield()
            id
        }) {
            assertEquals(lastId, it.id)
            announced.add(it.id)
        }
        coroutineScope {
            repeat(64) { launch { saver.save(event) } }
        }
        assertEquals((1L..64L).toList(), announced)
    }

    @Test fun invalidIdsUseNotificationFallbackAndSkipAnnouncements() = runBlocking {
        val deliveries = mutableListOf<Long?>()
        for (id in listOf(-1L, 0L)) {
            AlertManager.saveAlert({ id }) { deliveries.add(it) }
            AlertManager.AlertSaver({ id }) { throw AssertionError("Invalid ID announced") }.save(event)
        }
        assertEquals(listOf<Long?>(null, null), deliveries)
    }

    @Test fun announcementFailureDoesNotBlockLaterSavesAndCancellationPropagates() = runBlocking {
        val cancellation = CancellationException("released")
        val announced = mutableListOf<Long>()
        var id = 0L
        val saver = AlertManager.AlertSaver({ ++id }) {
            when (it.id) {
                1L -> error("Announcement failed")
                2L -> throw cancellation
                else -> announced.add(it.id)
            }
        }
        saver.save(event)
        assertSame(cancellation, runCatching { saver.save(event) }.exceptionOrNull())
        saver.save(event)
        assertEquals(listOf(3L), announced)
    }
}

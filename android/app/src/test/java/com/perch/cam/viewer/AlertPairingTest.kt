package com.perch.cam.viewer

import com.perch.cam.data.ViewerAlerts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class AlertPairingTest {
    private val owner = PairedCamera("front", "Door", 80, "owner-test", listOf("old"), "service")
    private val family = owner.copy(token = "g" + "a".repeat(16) + "." + "b".repeat(32))
    private val state = CameraListState(CameraSnapshot(listOf(owner), AlertCameraIds(listOf(owner.id))))
    private var enabled = true
    private val watcher = AlertPairing(state.snapshots.value.access.getValue(owner.id), state.snapshots) { enabled }

    private fun assertStale() {
        assertThrows(CancellationException::class.java) { watcher.current() }
        assertThrows(CancellationException::class.java) {
            runBlocking { watcher.fetchSnapshot(owner.id) { fail("Fetched a stale picture") } }
        }
        assertThrows(CancellationException::class.java) {
            watcher.commit { fail("Published stale details") }
        }
    }

    @Test fun replacementDuringSnapshotBlocksOwnerPostAndCannotBorrowFamilyAccess() {
        val calls = mutableListOf<Int>()
        val client = CameraClient(camera = watcher::current)
        assertFalse(client.isFamily)
        runBlocking {
            watcher.fetchSnapshot(owner.id) {
                assertFalse(Thread.holdsLock(ViewerAlertPrivacy))
                val result = state.add(family, { tag, number ->
                    assertEquals(owner.id, tag)
                    assertSame(owner, watcher.current())
                    calls.add(number)
                }) { assertEquals(listOf(3002, 3003), calls) }
                assertEquals(CameraStore.Addition.ADDED, result)
            }
        }
        assertSame(family, state.cameras.value.single())
        val next = AlertPairing(state.snapshots.value.access.getValue(family.id), state.snapshots) { enabled }
        assertTrue(CameraClient(camera = next::current).isFamily)
        assertThrows(CancellationException::class.java) { client.token }
        assertStale()
    }

    @Test fun failureOnEitherNotificationLeavesOwnerPaired() {
        for (failed in listOf(3002, 3003)) {
            val calls = mutableListOf<Int>()
            val result = state.add(family, { _, number ->
                calls.add(number)
                if (number == failed) throw SecurityException()
            }) { fail("Persisted replacement") }
            assertEquals(CameraStore.Addition.ALERTS_PENDING, result)
            assertEquals(listOf(3002, 3003), calls)
            assertSame(owner, watcher.current())
        }
    }

    @Test fun freshAndSameTokenPairingsSkipCleanupAndRefreshDetails() {
        val noCancel = { _: String, _: Int -> fail("Unexpected cleanup") }
        val other = owner.copy(id = "back")
        val moved = owner.copy(name = "Porch", hosts = listOf("new"))
        assertEquals(CameraStore.Addition.ADDED, state.add(other, noCancel) {})
        assertEquals(CameraStore.Addition.ADDED, state.add(moved, noCancel) {})
        assertEquals(moved, watcher.current())
        watcher.commit { assertEquals("Porch", it.name) }
        state.edit(refreshPairing(owner.id, owner.token, "Gate", listOf("latest"), owner.service)) {}
        assertEquals(listOf("latest"), watcher.current().hosts)
        state.edit(refreshPairing(owner.id, owner.token, "Gate", emptyList(), null)) {}
        assertStale()
    }

    @Test fun disabledViewerRemovedCameraAndForeignSnapshotCannotContinue() {
        assertThrows(CancellationException::class.java) {
            runBlocking { watcher.fetchSnapshot("back") { fail("Fetched another camera") } }
        }
        enabled = false
        assertThrows(IOException::class.java) { watcher.current() }
        assertThrows(IOException::class.java) { watcher.commit { fail("Posted while disabled") } }
        assertThrows(IOException::class.java) {
            runBlocking { watcher.saveSeen(4) { fail("Advanced while disabled") } }
        }
        enabled = true
        assertSame(owner, watcher.current())
        state.edit({ emptyList() }) {}
        assertStale()
    }

    @Test fun replacementAfterNotificationBlocksSeenWriteEvenForEmptyHistory() {
        var seen = -1L
        val delivery = AlertDelivery(owner.id, { seen }, { id -> watcher.saveSeen(id) { seen = it } },
            { ViewerAlerts.ALL }) { _, _, _ -> state.add(family, { _, _ -> }) {} }
        val event = CameraEvent(owner.id, 1L, EventKind.PERSON, "Visitor", "", 1L, false,
            ClipState.NONE, null, 0, false, null)
        assertThrows(CancellationException::class.java) { runBlocking { delivery.live(event) } }
        assertThrows(CancellationException::class.java) {
            runBlocking { delivery.catchUp(2L) { _, _ -> emptyList() } }
        }
        assertEquals(-1L, seen)
    }

    @Test fun replacementWaitingOnFinalPostClearsItBeforePublication() {
        val order = mutableListOf<String>()
        val started = CountDownLatch(1)
        val replace = FutureTask<CameraStore.Addition> {
            started.countDown()
            state.add(family, { _, number ->
                assertTrue(Thread.holdsLock(ViewerAlertPrivacy))
                order.add("clear $number")
            }) { order.add("save") }
        }
        watcher.commit {
            assertTrue(Thread.holdsLock(ViewerAlertPrivacy))
            Thread(replace).start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertSame(owner, watcher.current())
            order.add("post")
        }
        assertEquals(CameraStore.Addition.ADDED, replace.get(5, TimeUnit.SECONDS))
        assertEquals(listOf("post", "clear 3002", "clear 3003", "save"), order)
        assertStale()
    }
}

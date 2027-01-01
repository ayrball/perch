package com.perch.cam.viewer

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerAlertCleanupTest {
    private val privacy = ViewerAlertPrivacy
    private val calls = mutableListOf<Pair<String, Int>>()

    private fun both(tag: String) = listOf(tag to 3002, tag to 3003)

    @Test fun missingAndValidEmptyStoresAreCompleteButUnreadableStoresAreNot() {
        assertTrue(readCameraSnapshot(null) { throw AssertionError() }.alerts.complete)
        assertTrue(readCameraSnapshot("stored") { """{"cameras":[]}""" }.alerts.complete)
        for (decoded in listOf("", "broken", "{}", """{"cameras":null}""")) {
            val snapshot = readCameraSnapshot("stored") { decoded }
            assertTrue(snapshot.cameras.isEmpty())
            calls.clear()
            assertFalse(privacy.clearAlerts({ snapshot.alerts }, { sequenceOf("active" to 3002) }) { tag, id ->
                calls.add(tag to id)
            })
            assertEquals(both("active"), calls)
        }
    }

    @Test fun partialStoreStillClearsAccessibleIdsWithoutGrantingAccess() {
        val snapshot = readCameraSnapshot("stored") {
            """{"cameras":[{"v":1,"id":"good","port":80,"token":"test-only","hosts":["localhost"]},
                {"id":"partial"},null,{"id":"invalid id"}]}"""
        }
        assertEquals(listOf("good"), snapshot.cameras.map { it.id })
        assertFalse(privacy.clearAlerts({ snapshot.alerts }, { sequenceOf("old" to 3003) }) { tag, id ->
            calls.add(tag to id)
        })
        assertEquals(both("good") + both("partial") + both("old"), calls)
    }

    @Test fun incompleteSnapshotsBlockAddRemoveAndRefreshWithoutRewritingOrLosingIds() {
        val camera = PairedCamera("good", "Camera", 80, "test-only", listOf("localhost"))
        val partial = readCameraSnapshot("stored") {
            """{"cameras":[{"v":1,"id":"good","port":80,"token":"test-only","hosts":["localhost"]},
                {"id":"recoverable"}]}"""
        }
        val unreadable = readCameraSnapshot("stored") { "" }
        val changes = listOf<(List<PairedCamera>) -> List<PairedCamera>>(
            { it + camera.copy(id = "new") },
            { cameras -> cameras.filterNot { it.id == "good" } },
            refreshPairing("good", "test-only", "Changed", listOf("elsewhere"), null)
        )
        for (snapshot in listOf(partial, unreadable)) {
            for (change in changes) {
                assertEquals(null, snapshot.edit(change) { throw AssertionError("Unexpected write") })
                assertFalse(snapshot.alerts.complete)
            }
        }
        assertEquals(listOf("good", "recoverable"), partial.alerts.ids)
        assertEquals(listOf(camera), partial.cameras)
        assertTrue(unreadable.cameras.isEmpty())
        val empty = readCameraSnapshot(null) { throw AssertionError() }
        var writes = 0
        val added = checkNotNull(empty.edit(changes.first()) { writes++ })
        assertEquals(1, writes)
        assertTrue(added.alerts.complete)
        assertEquals(listOf("new"), added.alerts.ids)
    }

    @Test fun enumerationFailureStillClearsKnownCameras() {
        assertFalse(privacy.clearAlerts({ AlertCameraIds(listOf("a", "b")) }, { throw SecurityException() }) { tag, id ->
            calls.add(tag to id)
        })
        assertEquals(both("a") + both("b"), calls)
    }

    @Test fun failedCancellationDoesNotSkipOtherIdsOrCameras() {
        for (failed in both("a")) {
            calls.clear()
            assertFalse(privacy.clearAlerts({ AlertCameraIds(listOf("a", "b")) }, { sequenceOf("old" to 3003) }) { tag, id ->
                calls.add(tag to id)
                if ((tag to id) == failed) throw IllegalStateException()
            })
            assertEquals(both("a") + both("b") + both("old"), calls)
        }
    }

    @Test fun clearsOnlyTaggedViewerAlertsOncePerCamera() {
        val active = sequenceOf("backup" to 3001, "status" to 3004, "resume" to 1005,
            null to 3002, "a" to 3002, "old" to 3002, "old" to 3003)
        assertTrue(privacy.clearAlerts({ AlertCameraIds(listOf("a")) }, { active }) { tag, id -> calls.add(tag to id) })
        assertEquals(both("a") + both("old"), calls)
    }

    @Test fun removedCameraStillAttemptsOfflineAfterEventFailure() {
        assertFalse(privacy.clearCamera("removed") { tag, id ->
            calls.add(tag to id)
            throw SecurityException()
        })
        assertEquals(both("removed"), calls)
    }

    @Test fun cancellationAndErrorsStopCleanupEvenWhenWrapped() {
        for (cause in listOf(CancellationException("Stopped"), AssertionError())) {
            for (failure in listOf(cause, RuntimeException(cause))) {
                assertSame(cause, assertThrows(Throwable::class.java) {
                    privacy.clearAlerts({ AlertCameraIds(listOf("a")) }, { throw failure }) { _, _ -> throw AssertionError() }
                })
                assertSame(cause, assertThrows(Throwable::class.java) {
                    privacy.clearCamera("a") { _, _ -> throw failure }
                })
            }
        }
    }
}

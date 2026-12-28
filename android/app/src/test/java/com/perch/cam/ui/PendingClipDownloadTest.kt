package com.perch.cam.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingClipDownloadTest {
    private val pending = PendingClipDownload<String, String>()

    @Test fun rotationKeepsOriginalCameraAndClipUntilResumeAndUnlock() {
        val key = checkNotNull(pending.begin("front/42"))
        val restoredKey = checkNotNull(pending.waitingKey)
        assertEquals(key, restoredKey)
        assertNull(pending.begin("back/42"))
        assertTrue(pending.receive(restoredKey, "first.mp4"))
        assertNull(pending.waitingKey)
        assertNull(pending.take(resumed = false, locked = false))
        assertNull(pending.take(resumed = true, locked = true))
        assertTrue(pending.busy)
        assertNull(pending.begin("back/42"))
        assertFalse(pending.receive(key, "duplicate.mp4"))
        assertFalse(pending.receive(key, null))
        assertEquals("front/42" to "first.mp4", pending.take(resumed = true, locked = false))
        assertNull(pending.take(resumed = true, locked = false))
        assertFalse(pending.busy)
    }

    @Test fun abandonedResultAfterProcessDeathCannotClaimNewDownload() {
        val abandoned = checkNotNull(pending.begin("front/42"))
        val fresh = PendingClipDownload<String, String>()
        assertFalse(fresh.receive(abandoned, "unrelated.mp4"))
        assertFalse(fresh.busy)
        val key = checkNotNull(fresh.begin("back/42"))
        assertNotEquals(abandoned, key)
        assertFalse(fresh.receive(abandoned, "unrelated.mp4"))
        assertFalse(fresh.receive(abandoned, null))
        assertNull(fresh.take(resumed = true, locked = false))
        assertEquals(key, fresh.waitingKey)
        assertTrue(fresh.receive(key, "back.mp4"))
        assertEquals("back/42" to "back.mp4", fresh.take(resumed = true, locked = false))
    }

    @Test fun cancelledPickerCannotSupplyDestinationToRetry() {
        val first = checkNotNull(pending.begin("front/42"))
        assertFalse(pending.receive(first, null))
        assertFalse(pending.busy)
        val retry = checkNotNull(pending.begin("front/42"))
        assertNotEquals(first, retry)
        assertFalse(pending.receive(first, "old.mp4"))
        assertNull(pending.take(resumed = true, locked = false))
        assertTrue(pending.receive(retry, "new.mp4"))
        assertEquals("front/42" to "new.mp4", pending.take(resumed = true, locked = false))
    }
}

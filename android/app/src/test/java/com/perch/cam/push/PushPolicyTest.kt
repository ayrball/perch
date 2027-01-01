package com.perch.cam.push

import com.perch.cam.data.PhoneRole
import com.perch.cam.data.ViewerAlerts
import com.perch.cam.util.MiniJson
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class PushPolicyTest {
    private val device = UUID.randomUUID()
    private val wake = mapOf("perch" to "wake")
    private val now = 1_000_000L

    @Test fun freshInstallAndRoleChangesCannotSendOrReceive() {
        for (role in PhoneRole.values()) {
            assertFalse(PushPolicy.sends(role, null))
            assertFalse(PushPolicy.receives(role, null, ViewerAlerts.ALL))
            assertEquals(role == PhoneRole.CAMERA, PushPolicy.sends(role, "CAMERA"))
            assertEquals(role == PhoneRole.VIEWER, PushPolicy.receives(role, "VIEWER", ViewerAlerts.ALL))
        }
        assertFalse(PushPolicy.sends(PhoneRole.CAMERA, "VIEWER"))
        assertFalse(PushPolicy.receives(PhoneRole.VIEWER, "CAMERA", ViewerAlerts.ALL))
    }

    @Test fun genericWakeCannotBypassViewerFilters() {
        for (alerts in listOf(ViewerAlerts.OFF, ViewerAlerts.PEOPLE)) {
            assertFalse(PushPolicy.receives(PhoneRole.VIEWER, "VIEWER", alerts))
        }
        assertFalse(PushPolicy.show(emptyMap(), now, 0, 0))
        assertFalse(PushPolicy.show(mapOf("perch" to "event"), now, 0, 0))
        assertTrue(PushPolicy.show(wake, now, 0, 0))
    }

    @Test fun suppressRepeatedWakesAndRecentDirectAlertsButRecoverFromClockChanges() {
        assertFalse(PushPolicy.show(wake, now, now - 29_999, 0))
        assertFalse(PushPolicy.show(wake, now, 0, now - 1))
        assertTrue(PushPolicy.show(wake, now, now - 30_000, now - 30_000))
        assertTrue(PushPolicy.show(wake, now, now + 1, 0))
    }

    @Test fun coalesceOnlyWhileRetryIsLiveAndConsentStillMatches() {
        val id = device.toString()
        for (attempt in 0..2) assertTrue(PushPolicy.pending(now, now - 89_999, attempt, id, id))
        assertFalse(PushPolicy.pending(now, now - 90_000, 0, id, id))
        assertFalse(PushPolicy.pending(now, now - 1, 3, id, id))
        assertFalse(PushPolicy.pending(now, now - 1, 1, null, id))
        assertFalse(PushPolicy.pending(now, now - 1, 1, "new-consent", id))
        assertFalse(PushPolicy.pending(now, now + 1, 1, id, id))
    }

    @Test fun returningToAllRenewsOnlyAnOptedInSignedInViewer() {
        val viewer = PhoneRole.VIEWER
        for (old in listOf(ViewerAlerts.PEOPLE, ViewerAlerts.OFF)) {
            assertTrue(PushPolicy.renew(old, ViewerAlerts.ALL, viewer, viewer.name, true))
            assertFalse(PushPolicy.renew(old, ViewerAlerts.ALL, viewer, null, true))
            assertFalse(PushPolicy.renew(old, ViewerAlerts.ALL, viewer, viewer.name, false))
            assertFalse(PushPolicy.renew(old, ViewerAlerts.ALL, PhoneRole.CAMERA, viewer.name, true))
            assertFalse(PushPolicy.renew(ViewerAlerts.ALL, old, viewer, viewer.name, true))
        }
        assertFalse(PushPolicy.renew(ViewerAlerts.ALL, ViewerAlerts.ALL, viewer, viewer.name, true))
    }

    @Test fun retriesRestoreTheOriginalEventIdOrDiscardInvalidWork() {
        val event = WakeEvent()
        val original = PushAction.WAKE.body(event = event)
        repeat(PushPolicy.RETRIES) {
            val restored = requireNotNull(WakeEvent.restore(event.eventId.toString()))
            assertEquals(original, PushAction.WAKE.body(event = restored))
        }
        assertNotEquals(original, PushAction.WAKE.body(event = WakeEvent()))
        assertNull(WakeEvent.restore(null))
        assertNull(WakeEvent.restore("invalid"))
        assertThrows(IllegalArgumentException::class.java) { PushAction.WAKE.body() }
    }

    @Test fun wakeAndRemoveNeverIncludeTheMessagingToken() {
        assertEquals("/v1/push/wake", PushAction.WAKE.path)
        val event = WakeEvent()
        assertEquals(mapOf("eventId" to event.eventId.toString()),
            MiniJson.parseObject(PushAction.WAKE.body(device, "test-token", event)))
        assertEquals("/v1/push/remove", PushAction.REMOVE.path)
        assertEquals(mapOf("device" to device.toString()),
            MiniJson.parseObject(PushAction.REMOVE.body(device, "test-token")))
        assertThrows(IllegalArgumentException::class.java) { PushAction.REMOVE.body() }
    }

    @Test fun refreshReusesDeviceIdAndSendsOnlyTheLatestToken() {
        assertEquals("/v1/push/register", PushAction.REGISTER.path)
        for (token in listOf("first", "second")) {
            assertEquals(mapOf("device" to device.toString(), "token" to token),
                MiniJson.parseObject(PushAction.REGISTER.body(device, token)))
        }
        assertThrows(IllegalArgumentException::class.java) { PushAction.REGISTER.body(null, "token") }
        assertThrows(IllegalArgumentException::class.java) { PushAction.REGISTER.body(device, " ") }
    }
}

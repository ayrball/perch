package com.perch.cam.viewer

import com.perch.cam.data.PerchSettings
import com.perch.cam.data.PhoneRole
import com.perch.cam.data.ViewerAlerts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertStartTest {
    private val viewer = PerchSettings(role = PhoneRole.VIEWER, viewerAlerts = ViewerAlerts.PEOPLE)
    private val calls = mutableListOf<String>()
    private val warn: () -> Unit = { calls.add("warn") }
    private val clear: () -> Unit = { calls.add("clear") }
    private val stop: () -> Unit = { calls.add("stop") }
    private val unreadable = readCameraSnapshot("saved") { "" }

    private fun assertIdle(plan: AlertStart) {
        calls.clear()
        plan.request({ throw AssertionError() }, warn, clear)
        assertFalse(plan.promote({ throw AssertionError() }, warn, clear, stop))
        assertEquals(listOf("clear", "clear", "stop"), calls)
    }

    @Test fun offAndOtherRolesNeverReadOrWarn() {
        for (settings in listOf(viewer.copy(viewerAlerts = ViewerAlerts.OFF),
            viewer.copy(role = PhoneRole.CAMERA), viewer.copy(role = PhoneRole.UNSET))) {
            assertIdle(AlertStart.decide(settings) { throw AssertionError() })
        }
    }

    @Test fun firstInstallAndConfirmedEmptyClearRecovery() {
        assertIdle(AlertStart.decide(viewer) { readCameraSnapshot(null) { throw AssertionError() } })
        assertIdle(AlertStart.decide(viewer) { readCameraSnapshot("""{"cameras":[]}""") { it } })
    }

    @Test fun initialReadFailureCannotLookLikeAnEmptyList() {
        val failed = initialCameraSnapshot({ throw ClassCastException() }, { it })
        assertEquals(AlertStart.UNREADABLE, AlertStart.decide(viewer) { failed })
        assertFalse(failed.alerts.complete)
    }

    @Test fun unreadableBootAndStickyRestartEachWarnOnceWithoutStarting() {
        val plan = AlertStart.decide(viewer) { unreadable }
        plan.request({ throw AssertionError() }, warn, clear)
        assertEquals(listOf("warn"), calls)
        calls.clear()
        assertFalse(plan.promote({ throw AssertionError() }, warn, clear, stop))
        assertEquals(listOf("warn", "stop"), calls)
    }

    @Test fun partialListSurvivesRefusalAndClearsOnlyAfterForegroundRetry() {
        val row = """{"v":1,"id":"front","port":80,"token":"test-only","hosts":["localhost"]}"""
        val partial = readCameraSnapshot("""{"cameras":[$row,{}]}""") { it }
        assertFalse(partial.alerts.complete)
        val plan = AlertStart.decide(viewer) { partial }
        plan.request({ calls.add("request"); throw IllegalStateException() }, warn, clear)
        plan.request({ calls.add("tap"); true }, warn, clear)
        assertEquals(listOf("request", "warn", "tap"), calls)
        assertTrue(plan.promote({ calls.add("foreground") }, warn, clear, stop))
        assertEquals(listOf("request", "warn", "tap", "foreground", "clear"), calls)
    }

    @Test fun failedNoticeOperationsDoNotRetryOrChangeServiceOutcome() {
        val refused: () -> Unit = { calls.add("refused"); throw SecurityException() }
        AlertStart.READY.request({ false }, refused, clear)
        assertFalse(AlertStart.UNREADABLE.promote({ throw AssertionError() }, refused, clear, stop))
        assertTrue(AlertStart.READY.promote({}, warn, refused, stop))
        assertEquals(listOf("refused", "refused", "stop", "refused"), calls)
    }
}

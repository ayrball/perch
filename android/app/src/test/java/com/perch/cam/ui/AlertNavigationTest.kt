package com.perch.cam.ui

import com.perch.cam.MainActivity
import com.perch.cam.data.PhoneRole
import com.perch.cam.restorePendingCamera
import com.perch.cam.savePendingCamera
import com.perch.cam.viewer.AlertAccess
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlertNavigationTest {
    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 3, 9)
    private val cameras = listOf("A", "B")
    private fun target(time: Long) = OpenCamera("B", true, time).dayTarget(cameras, today, zone)

    private class AlertState {
        val fields = mutableMapOf<String, Any>()

        fun save(request: OpenRequest?) {
            request.savePendingCamera(
                { key, value -> fields[key] = value },
                { key, value -> fields[key] = value },
                { key, value -> fields[key] = value }
            )
        }

        fun restore() = restorePendingCamera(
            { fields[it] as? String },
            { key, fallback -> fields[key] as? Boolean ?: fallback },
            { fields[it] as? Long ?: 0L }
        )
    }

    @Test fun liveAndDayAlertsSurviveRecreationBeforeUnlock() {
        for (day in listOf(false, true)) {
            val state = AlertState()
            val alert = OpenCamera("A", day, 1234L)
            state.save(alert)
            assertEquals(setOf(MainActivity.EXTRA_CAMERA_ID, MainActivity.EXTRA_SHOW_DAY, MainActivity.EXTRA_EVENT_TIMESTAMP), state.fields.keys)
            assertEquals(alert, state.restore())
        }
    }

    @Test fun olderSavedAlertsWithoutADiscriminatorOpenDay() {
        val state = AlertState()
        state.fields[MainActivity.EXTRA_CAMERA_ID] = "B"
        state.fields[MainActivity.EXTRA_EVENT_TIMESTAMP] = 456L
        assertEquals(OpenCamera("B", true, 456L), state.restore())
    }

    @Test fun consumedAlertsAndSettingsDoNotRestoreACamera() {
        for (request in listOf(null, OpenSettings)) {
            val state = AlertState()
            state.save(request)
            assertEquals(emptySet<String>(), state.fields.keys)
            assertNull(state.restore())
        }
    }

    @Test fun viewerWarningOpensLocalDriveFromEmptyHomeAndBackReturnsHome() {
        val pages = mutableListOf<Page>()
        pages.openSettingsWarning(PhoneRole.VIEWER, driveConnected = true)
        assertEquals(Page.LocalDrive, pages.removeLastOrNull())
        assertNull(pages.lastOrNull())
    }

    @Test fun repeatedDriveWarningsReplaceAnOldCameraDestination() {
        val pages = mutableListOf<Page>(Page.Live("A"), Page.CameraSettings(AlertAccess("A"), 0))
        repeat(2) { pages.openSettingsWarning(PhoneRole.VIEWER, driveConnected = true) }
        assertEquals(listOf(Page.LocalDrive), pages)
    }

    @Test fun staleWarningsLeaveDisconnectedViewersAndSetupAlone() {
        val pages = mutableListOf<Page>(Page.AddCamera)
        pages.openSettingsWarning(PhoneRole.VIEWER, driveConnected = false)
        assertEquals(listOf(Page.AddCamera), pages)
        pages.clear()
        pages.openSettingsWarning(PhoneRole.UNSET, driveConnected = true)
        assertNull(pages.lastOrNull())
    }

    @Test fun cameraWarningsStillOpenCameraSettings() {
        val pages = mutableListOf<Page>(Page.OwnClips)
        for (connected in listOf(true, false)) {
            pages.openSettingsWarning(PhoneRole.CAMERA, connected)
            assertEquals(listOf(Page.Settings), pages)
        }
    }

    @Test fun driveConsentRestoresTheDestinationAndBackPathWithoutCameraDetails() {
        for (stack in listOf(listOf(Page.LocalDrive), listOf(Page.Settings, Page.LocalDrive))) {
            val saved = stack.savedSettings(PhoneRole.VIEWER)!!
            // The destination must survive while the viewer waits for unlock.
            assertEquals(stack, saved.restore(PhoneRole.VIEWER, driveConnected = true, keyguardClear = false))
            assertNull(saved.restore(PhoneRole.VIEWER, driveConnected = false, keyguardClear = true))
            assertNull(saved.restore(PhoneRole.CAMERA, driveConnected = true, keyguardClear = true))
            assertNull(saved.restore(PhoneRole.UNSET, driveConnected = true, keyguardClear = true))
        }
        assertNull(listOf(Page.Live("A")).savedSettings(PhoneRole.VIEWER))
        assertNull(listOf(Page.Settings).savedSettings(PhoneRole.VIEWER))
    }

    @Test fun cameraSettingsStillRequireCameraRoleAndClearKeyguard() {
        val saved = listOf(Page.Settings).savedSettings(PhoneRole.CAMERA)!!
        assertEquals(listOf(Page.Settings), saved.restore(PhoneRole.CAMERA, false, true))
        assertNull(saved.restore(PhoneRole.CAMERA, true, false))
        assertNull(saved.restore(PhoneRole.VIEWER, true, true))
    }

    @Test fun localMidnightSelectsTheRightCameraAcrossDaylightSaving() {
        val midnight = today.atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals("B" to 0, target(midnight))
        assertEquals("B" to 1, target(midnight - 1))
        assertEquals("B" to 2, target(midnight - 86_400_000L))
    }

    @Test fun missingAndFutureTimesOpenToday() {
        assertEquals("B" to 0, target(0))
        assertEquals("B" to 0, target(today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()))
    }

    @Test fun liveAndRemovedCamerasDoNotChangeDay() {
        assertNull(OpenCamera("B", false).dayTarget(cameras, today, zone))
        assertNull(OpenCamera("C", true).dayTarget(cameras, today, zone))
    }
}

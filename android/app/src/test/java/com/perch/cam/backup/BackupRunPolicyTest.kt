package com.perch.cam.backup

import com.perch.cam.data.PerchSettings
import com.perch.cam.data.PhoneRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupRunPolicyTest {
    private val start = PerchSettings(
        googleDriveConnected = true, googleDriveAccount = "first",
        cameraId = "camera", cameraName = "Porch",
        driveKeepDays = 10, driveMaxGb = 5, wifiOnly = true
    )

    private fun viewerJobs(settings: PerchSettings) = buildList<String> {
        applyViewerBackupPolicy(
            settings,
            updatePeriodic = { add("update") },
            enqueueIndependent = { add("independent") },
            cancel = { add("cancel") }
        )
    }

    @Test fun enablingViewerUploadsAndChangingNetworkStartIndependentWorkWithoutCancelling() {
        val disabled = start.copy(role = PhoneRole.VIEWER, autoUpload = false)
        val enabled = disabled.copy(autoUpload = true)
        val unrestricted = enabled.copy(wifiOnly = false)
        val expected = listOf("update", "independent")
        assertEquals(expected, viewerJobs(enabled))
        assertEquals(expected, viewerJobs(unrestricted))
        assertTrue(BackupRunPolicy.allows(enabled, unrestricted, false))
        assertFalse(BackupRunPolicy.allows(unrestricted, enabled, null))
        assertFalse(BackupRunPolicy.allows(unrestricted, enabled, false))
    }

    @Test fun viewerChangesCannotScheduleDisabledOrDisconnectedBackupOrChangeCameraJobs() {
        val viewer = start.copy(role = PhoneRole.VIEWER)
        assertEquals(listOf("cancel"), viewerJobs(viewer.copy(autoUpload = false, wifiOnly = false)))
        assertEquals(listOf("cancel"), viewerJobs(viewer.copy(googleDriveConnected = false)))
        assertEquals(listOf("cancel"), viewerJobs(viewer.copy(googleDriveAccount = "")))
        assertTrue(viewerJobs(start.copy(role = PhoneRole.CAMERA)).isEmpty())
        assertTrue(viewerJobs(start.copy(role = PhoneRole.UNSET)).isEmpty())
    }

    @Test fun onlyOnWifiRequiresKnownUnmeteredNetworkAtStartAndDuringRun() {
        assertFalse(BackupRunPolicy.allows(start, start, false))
        assertFalse(BackupRunPolicy.allows(start, start, null))
        assertTrue(BackupRunPolicy.allows(start, start, true))
        assertFalse(BackupRunPolicy.allows(start, start, false))
    }

    @Test fun enablingOnlyOnWifiOverridesOldConnectedJob() {
        val unrestricted = start.copy(wifiOnly = false)
        assertTrue(BackupRunPolicy.allows(unrestricted, unrestricted, false))
        assertFalse(BackupRunPolicy.allows(unrestricted, start, false))
        assertFalse(BackupRunPolicy.allows(unrestricted, start, null))
        assertTrue(BackupRunPolicy.allows(unrestricted, start, true))
    }

    @Test fun unrestrictedBackupDoesNotRequireMeteringInformation() {
        val unrestricted = start.copy(wifiOnly = false)
        assertTrue(BackupRunPolicy.allows(unrestricted, unrestricted, null))
        assertTrue(BackupRunPolicy.allows(start, unrestricted, null))
        assertTrue(BackupRunPolicy.allows(start, unrestricted, false))
    }

    @Test fun disabledOrDisconnectedBackupCannotStartOrContinue() {
        for (latest in listOf(
            start.copy(autoUpload = false),
            start.copy(googleDriveConnected = false),
            start.copy(googleDriveAccount = " ")
        )) {
            assertFalse(BackupRunPolicy.allows(latest, latest, true))
            assertFalse(BackupRunPolicy.allows(start, latest, true))
        }
    }

    @Test fun accountCameraAndRetentionChangesStopEvenUnrestrictedBackup() {
        val old = start.copy(wifiOnly = false)
        for (latest in listOf(
            old.copy(googleDriveAccount = "second"),
            old.copy(cameraId = "other"),
            old.copy(cameraName = "Door"),
            old.copy(driveKeepDays = 0),
            old.copy(driveMaxGb = 0)
        )) {
            assertFalse(BackupRunPolicy.allows(old, latest, true))
        }
    }
}

package com.perch.cam.backup

import androidx.work.ListenableWorker.Result
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.PhoneRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun changedOrMissingNetworkIsUnknownEvenWhenTheFirstWasMetered() = runBlocking {
        for (unmetered in listOf(false, true)) {
            assertEquals(unmetered, BackupRunPolicy.stableUnmetered("first", unmetered, "first"))
            for (after in listOf("second", null)) {
                val state = BackupRunPolicy.stableUnmetered("first", unmetered, after)
                assertNull(state)
                val guard = BackupRunGuard(start, { start }) { state }
                assertFalse(guard.current())
                assertEquals(Result.retry(), guard.finish(Result.success(), 0))
            }
        }
    }

    @Test fun unknownNetworkStopsTheWholeRunAndUsesTheExistingRetryCap() = runBlocking {
        for (attempt in listOf(0, 7, 8, 9)) {
            var checks = 0
            val guard = BackupRunGuard(start, { start }) {
                check(++checks == 1)
                null
            }
            assertFalse(guard.current())
            assertFalse(guard.canClaim())
            assertFalse(guard.current())
            assertEquals(1, checks)
            val expected = if (attempt < 8) Result.retry() else Result.success()
            assertEquals(expected, guard.finish(Result.success(), attempt))
        }
    }

    @Test fun unknownNetworkDuringAuthStopsStatusWritesAndNotifications() = runBlocking {
        var network: Boolean? = true
        val guard = BackupRunGuard(start, { start }) { network }
        assertTrue(guard.current())
        network = null
        val result = stopForDriveAuth(
            guard::current, Any(),
            recordNeedsAuth = { error("Unexpected status write") },
            notify = { error("Unexpected notification") }
        )
        network = true
        assertFalse(guard.current())
        assertEquals(Result.retry(), guard.finish(result, 0))
    }

    @Test fun meteredAndCompletedRunsNeverProbeAgainForRetry() = runBlocking {
        for (allowed in listOf(false, true)) {
            var network: Boolean? = allowed
            val guard = BackupRunGuard(start, { start }) { network }
            assertEquals(allowed, guard.current())
            network = null
            if (!allowed) assertFalse(guard.current())
            assertEquals(Result.success(), guard.finish(Result.success(), 0))
        }
        val unrestricted = start.copy(wifiOnly = false)
        val guard = BackupRunGuard(unrestricted, { unrestricted }) { error("Unexpected probe") }
        assertTrue(guard.current())
        assertEquals(Result.success(), guard.finish(Result.success(), 0))
    }

    @Test fun changesDuringProbeOrBeforeFinishSuppressUnknownNetworkRetry() = runBlocking {
        for (changed in listOf(
            start.copy(autoUpload = false), start.copy(googleDriveConnected = false),
            start.copy(googleDriveAccount = ""), start.copy(googleDriveAccount = "second"),
            start.copy(cameraId = "other"), start.copy(cameraName = "Door"),
            start.copy(driveKeepDays = 0), start.copy(driveMaxGb = 0),
            start.copy(wifiOnly = false)
        )) {
            var latest = start
            val during = BackupRunGuard(start, { latest }) {
                latest = changed
                null
            }
            assertEquals(!changed.wifiOnly, during.current())
            latest = start
            assertEquals(Result.success(), during.finish(Result.success(), 0))

            val after = BackupRunGuard(start, { latest }) { null }
            assertFalse(after.current())
            latest = changed
            assertEquals(Result.success(), after.finish(Result.success(), 0))
        }
        val tightened = BackupRunGuard(start.copy(wifiOnly = false), { start }) { null }
        assertFalse(tightened.current())
        assertEquals(Result.success(), tightened.finish(Result.success(), 0))
    }

    @Test fun cancellationDuringFinalSettingsReadCannotReturnRetry() {
        var returned = false
        val failure = runCatching {
            runBlocking {
                var finishing = false
                val guard = BackupRunGuard(start, {
                    if (finishing) cancel()
                    start
                }) { null }
                assertFalse(guard.current())
                finishing = true
                guard.finish(Result.success(), 0)
                returned = true
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(returned)
    }
}

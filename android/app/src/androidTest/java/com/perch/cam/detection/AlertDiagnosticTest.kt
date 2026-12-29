package com.perch.cam.detection

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.DiagnosticWindow
import com.perch.cam.data.AlertDao
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AlertDiagnosticTest {
    @Test fun databaseFailureOmitsPrivateDetailsAndKeepsNotificationFallback() = runBlocking {
        val detail = "private-event-${UUID.randomUUID()}"
        val logs = DiagnosticWindow()
        val deliveries = mutableListOf<Long?>()
        AlertManager.saveAlert({ throw IllegalStateException(detail) }) { deliveries.add(it) }
        assertEquals(listOf<Long?>(null), deliveries)
        logs.assertPrivate("Could not save alert", detail)
    }

    @Test fun snapshotFailureOmitsTheFilePathAndCause() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val unused = Proxy.newProxyInstance(AlertDao::class.java.classLoader, arrayOf(AlertDao::class.java)) {
            _, _, _ -> error("Unexpected database call")
        } as AlertDao
        val alerts = AlertManager(context, unused)
        val file = "snapshot-${UUID.randomUUID()}.jpg"
        val cause = "detail-${UUID.randomUUID()}"
        val logs = DiagnosticWindow()
        try {
            alerts.onMotion { throw IOException("/private/$file", IllegalStateException(cause)) }
        } finally {
            // Capture is synchronous. Cancel the delayed motion event before it sends an alert.
            alerts.release()
        }
        logs.assertPrivate("Snapshot failed", file, cause)
    }
}

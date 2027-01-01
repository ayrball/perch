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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertTrue

@RunWith(AndroidJUnit4::class)
class AlertDiagnosticTest {
    @Test fun burstPublishesEverySavedIdInOrderEvenAfterAnInsertFails() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val attempts = AtomicLong()
        val dao = Proxy.newProxyInstance(AlertDao::class.java.classLoader, arrayOf(AlertDao::class.java)) {
            _, method, _ ->
            check(method.name == "insertAlert")
            val id = attempts.getAndIncrement()
            if (id == 0L) -1L else id
        } as AlertDao
        val published = CopyOnWriteArrayList<Long>()
        val done = CountDownLatch(64)
        val alerts = AlertManager(context, dao) { event ->
            published.add(event.id)
            if (event.id > 0) done.countDown()
        }
        try {
            // Greetings create silent events. This test uses a fake alert database and plays no sound.
            repeat(65) { alerts.onGreeted("test") }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals((1L..64L).toList(), published.toList())
        } finally {
            alerts.release()
        }
    }

    @Test fun releaseCancelsAnActiveInsertBeforeItCanAnnounce() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val unused = Proxy.newProxyInstance(AlertDao::class.java.classLoader, arrayOf(AlertDao::class.java)) {
            _, _, _ -> error("Unexpected database call")
        } as AlertDao
        val dao = object : AlertDao by unused {
            override suspend fun insertAlert(event: com.perch.cam.data.AlertEvent): Long {
                entered.countDown()
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    cancelled.countDown()
                }
            }
        }
        val published = CopyOnWriteArrayList<Long>()
        val alerts = AlertManager(context, dao) { published.add(it.id) }
        try {
            alerts.onGreeted("test")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        } finally {
            alerts.release()
        }
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
        assertTrue(published.isEmpty())
    }

    @Test fun aBrokenAnnouncementDoesNotExposePrivateDetailsOrStopLaterDelivery() = runBlocking {
        val detail = "private-announcement-${UUID.randomUUID()}"
        val logs = DiagnosticWindow()
        val delivered = mutableListOf<Long>()
        var id = 0L
        val saver = AlertManager.AlertSaver({ ++id }) {
            if (it.id == 1L) throw IOException(detail)
            delivered.add(it.id)
        }
        val event = com.perch.cam.data.AlertEvent(
            type = com.perch.cam.data.AlertType.GREETING, title = "test", description = detail
        )
        repeat(2) { saver.save(event) }
        assertEquals(listOf(2L), delivered)
        logs.assertPrivate("Could not announce alert", detail)
    }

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

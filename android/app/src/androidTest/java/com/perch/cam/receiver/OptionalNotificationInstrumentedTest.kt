package com.perch.cam.receiver

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.service.RecordingService
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OptionalNotificationInstrumentedTest {
    // No base context, so no call can reach the real notification manager.
    private class FailingContext : ContextWrapper(null) {
        var setupAttempts = 0
        var managerAttempts = 0

        override fun getPackageName(): String {
            setupAttempts++
            throw SecurityException("Cannot create resume intent")
        }

        override fun getSystemService(name: String): Any {
            assertEquals(Context.NOTIFICATION_SERVICE, name)
            managerAttempts++
            throw IllegalStateException("Notification manager unavailable")
        }
    }

    @Test fun resumeSurvivesIntentSetupFailure() {
        val context = FailingContext()
        ResumeNotifier.notify(context, ResumeNotifier.Reason.BOOT)
        assertEquals(1, context.setupAttempts)
    }

    @Test fun cancelSurvivesManagerFailure() {
        val context = FailingContext()
        ResumeNotifier.cancel(context)
        assertEquals(1, context.managerAttempts)
    }

    @Test
    fun failedStatusUpdateReturnsAndAllowsAnotherUpdate() {
        // Construct the lifecycle owner on the main thread. Never start or bind the service.
        lateinit var service: RecordingService
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            service = RecordingService()
        }
        val context = FailingContext()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply {
            isAccessible = true
            invoke(service, context)
        }
        RecordingService::class.java.getDeclaredField("foregroundStarted").apply {
            isAccessible = true
            setBoolean(service, true)
        }
        val update = RecordingService::class.java.getDeclaredMethod("updateNotification")
        update.isAccessible = true
        repeat(2) { update.invoke(service) }
        assertEquals(2, context.managerAttempts)
    }
}

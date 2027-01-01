package com.perch.cam.ui

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.MainActivity
import com.perch.cam.NotificationSlot.VIEWER_RECOVERY
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.PhoneRole
import com.perch.cam.receiver.ResumeNotifier
import com.perch.cam.viewer.AlertStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The isolated runner uses a plain Application. Never launch Perch or send a system notification. */
@SdkSuppress(minSdkVersion = 30)
class AlertRecoveryInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // Capture the actual activity intent before Android wraps it. Never call PendingIntent.send().
    private fun recoveryTap(): Intent {
        check(instrumentation is DriveUiTestRunner && context.packageName.endsWith(".driveuitest"))
        lateinit var tap: Intent
        var token: PendingIntent? = null
        try {
            val notice = ResumeNotifier.build(context, ResumeNotifier.Reason.ALERTS_BLOCKED) { code, intent, flags ->
                assertEquals(VIEWER_RECOVERY.id, code)
                assertEquals(PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, flags)
                tap = Intent(intent)
                requireNotNull(PendingIntent.getActivity(context, code, intent, flags)).also { token = it }
            }
            assertEquals(requireNotNull(token), notice.contentIntent)
            assertEquals("Perch alerts are off", notice.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertEquals("Tap to open Perch and try again.", notice.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertTrue(notice.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(ComponentName(context, MainActivity::class.java), tap.component)
            assertEquals(MainActivity.ACTION_RETRY_ALERTS, tap.action)
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP, tap.flags)
            assertNull(tap.data)
            assertNull(tap.extras)
            return tap
        } finally {
            token?.cancel()
        }
    }

    @Test fun recoveryOverridesOldAndIncomingNavigationAndDoesNotReplay() {
        val tap = recoveryTap()
        val camera = Intent().putExtra(MainActivity.EXTRA_CAMERA_ID, "synthetic")
            .putExtra(MainActivity.EXTRA_SHOW_DAY, true)
        val settings = Intent().putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
        val mixed = Intent(tap).putExtras(camera).putExtras(settings)
        compose.runOnUiThread {
            // Construct the activity without onCreate, so no preferences, services or accounts are used.
            val retained = MainActivity()
            for ((old, expected) in listOf(camera to OpenCamera("synthetic", true), settings to OpenSettings)) {
                instrumentation.callActivityOnNewIntent(retained, old)
                assertEquals(expected, retained.pending)
                val before = retained.alertRetry
                instrumentation.callActivityOnNewIntent(retained, mixed)
                assertNull(retained.pending)
                assertEquals(before + 1, retained.alertRetry)
                val saved = Bundle().also(retained::saveRequests)
                val restored = MainActivity()
                restored.restoreRequests(retained.intent, saved)
                assertNull(restored.pending)
                assertEquals(0, restored.alertRetry)
            }
            val fresh = MainActivity()
            fresh.restoreRequests(mixed, null)
            assertNull(fresh.pending)
            assertEquals(1, fresh.alertRetry)
        }
    }

    @Test fun retainedViewerRetriesOncePerTapAndWaitsForUnlock() {
        val tap = recoveryTap()
        val retained = compose.runOnUiThread { MainActivity() }
        val locked = mutableStateOf(false)
        val settings = PerchSettings(role = PhoneRole.VIEWER)
        val attempts = mutableListOf<Int>()
        val displays = requireNotNull(context.getSystemService(DisplayManager::class.java))
        val display = requireNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        compose.withOffscreenContent(context.createDisplayContext(display), display, 320, 640, content = {
            val retry = retained.alertRetry
            ViewerAlertStartEffect(settings, AlertStart.READY, retry, { locked.value }) {
                // Simulate Android refusing the request. No service or network runs.
                AlertStart.READY.request({ attempts.add(retry); false }, {}, { throw AssertionError() })
            }
        }) {
            compose.runOnIdle {
                assertEquals(listOf(0), attempts)
                instrumentation.callActivityOnNewIntent(retained, tap)
            }
            compose.runOnIdle {
                assertEquals(listOf(0, 1), attempts)
                locked.value = true
                instrumentation.callActivityOnNewIntent(retained,
                    Intent().putExtra(MainActivity.EXTRA_CAMERA_ID, "waiting"))
            }
            compose.runOnIdle {
                assertEquals(OpenCamera("waiting", false), retained.pending)
                instrumentation.callActivityOnNewIntent(retained, tap)
                assertNull(retained.pending)
                assertEquals(2, retained.alertRetry)
            }
            compose.runOnIdle {
                assertEquals(listOf(0, 1), attempts)
                locked.value = false
            }
            compose.runOnIdle { assertEquals(listOf(0, 1, 2), attempts) }
        }
    }
}

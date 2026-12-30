package com.perch.cam.viewer

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import com.perch.cam.MainActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ViewerAlertPrivacyInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val camera = "Private porch"
    private val event = CameraEvent("Aa", 42L, EventKind.PERSON, "Visitor detected", "Private description",
        1_700_000_000_000L, true, ClipState.READY, 2L, 0L, false, null)
    private val picture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)

    private fun assertPrivate(alert: Notification) {
        assertEquals(Notification.VISIBILITY_PRIVATE, alert.visibility)
        assertNotNull(alert.contentIntent)
        val extras = alert.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        for (sensitive in listOf(camera, event.title, event.description, "37 more")) {
            assertFalse(title.contains(sensitive))
            assertFalse(text.contains(sensitive))
        }
        assertNull(alert.getLargeIcon())
        assertFalse(extras.containsKey(Notification.EXTRA_PICTURE))
        assertFalse(extras.containsKey(Notification.EXTRA_LARGE_ICON_BIG))
    }

    private val fileName = "test-privacy-${System.nanoTime()}"
    private val prefs = context.getSharedPreferences(fileName, Context.MODE_PRIVATE)
    private val privacy = ViewerAlertPrivacy

    @Test fun upgradeRemovesLegacyDetailsOnceAndKeepsNewAlerts() {
        prefs.edit().putBoolean("unlock", true).apply()
        var cleared = 0
        repeat(2) { privacy.migrateLockedAlerts(prefs) { cleared++ } }
        assertEquals(1, cleared)
        assertTrue(privacy.locked(prefs))
    }

    @Test fun upgradeLeavesUnlockedAlertsAlone() {
        privacy.migrateLockedAlerts(prefs) { error("Unexpected clear") }
        assertFalse(privacy.locked(prefs))
    }

    @Test fun interruptedUpgradeRetriesOnNextStart() {
        prefs.edit().putBoolean("unlock", true).apply()
        runCatching { privacy.migrateLockedAlerts(prefs) { error("Interrupted") } }
        var cleared = false
        privacy.migrateLockedAlerts(prefs) { cleared = true }
        assertTrue(cleared)
    }

    @Test fun messageOpensItsCameraAndDateButMovementOpensLive() {
        val intent = privacy.eventIntent(context, event.copy(kind = EventKind.MESSAGE))
        assertEquals(event.cameraId, intent.getStringExtra(MainActivity.EXTRA_CAMERA_ID))
        assertTrue(intent.getBooleanExtra(MainActivity.EXTRA_SHOW_DAY, false))
        assertEquals(event.timestamp, intent.getLongExtra(MainActivity.EXTRA_EVENT_TIMESTAMP, 0))
        assertFalse(privacy.eventIntent(context, event).getBooleanExtra(MainActivity.EXTRA_SHOW_DAY, true))
    }

    @Test fun clearsBothNotificationTagsEvenWhenSnoozed() {
        val targets = mutableListOf<Pair<String, Int>>()
        privacy.clearCamera("Aa") { id, number -> targets.add(id to number) }
        assertEquals(listOf("Aa" to 3002, "Aa" to 3003), targets)
    }

    @After fun cleanup() {
        context.deleteSharedPreferences(fileName)
        picture.recycle()
    }

    private fun build(locked: Boolean, item: CameraEvent = event) =
        privacy.eventNotification(context, camera, item, 37, item.timestamp, picture, locked)

    @Test fun lockHidesThePictureAndTextForEveryEventKind() {
        EventKind.entries.forEach { kind ->
            val alert = build(true, event.copy(kind = kind))
            assertPrivate(alert)
            assertEquals("New Perch alert", alert.extras.getCharSequence(Notification.EXTRA_TITLE))
            assertEquals(event.timestamp, alert.`when`)
        }
    }

    @Test fun offlineWarningHidesTheNameOnlyUnderLock() {
        val hidden = privacy.offlineNotification(context, event.cameraId, camera, true)
        val detailed = privacy.offlineNotification(context, event.cameraId, camera, false)
        assertPrivate(hidden)
        for (warning in listOf(hidden, detailed)) {
            assertTrue((warning.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
        }
        assertEquals("Camera offline", hidden.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals("Cannot reach $camera", detailed.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertNotEquals(hidden.contentIntent, build(true).contentIntent)
    }

    @Test fun normalNotificationsRetainPictureAndCount() {
        val alert = build(false)
        assertEquals(event.title, alert.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals("$camera, and 37 more", alert.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertNotNull(alert.getLargeIcon())
        assertTrue(alert.extras.containsKey(Notification.EXTRA_PICTURE))
    }

    @Test fun camerasWithCollidingHashCodesHaveDifferentTapTargets() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val first = build(true).contentIntent
        val other = build(true, event.copy(cameraId = "BB")).contentIntent
        assertNotEquals(first, other)
        assertEquals(first, build(false).contentIntent)
    }

    @Test fun lockClearsOnlyEventAndOfflineAlerts() {
        val ids = listOf(1005, 3001, 3002, 3003, 3004)
        assertEquals(listOf(3002, 3003), ids.filter(privacy::isViewerAlert))
        assertFalse(privacy.locked(prefs))
        var cleared = 0
        privacy.setLock(prefs, true) {
            assertTrue(privacy.locked(prefs))
            cleared++
        }
        privacy.setLock(prefs, false) { error("must keep current alerts") }
        assertFalse(privacy.locked(prefs))
        assertEquals(1, cleared)
    }

    @Test fun anExistingLockSettingIsRespectedWithoutFetchingASnapshot() = runBlocking {
        prefs.edit().putBoolean("unlock", true).apply()
        assertNull(privacy.fetchPicture(prefs, true) { error("private snapshot requested") })
        privacy.setLock(prefs, false) {}
        assertNull(privacy.fetchPicture(prefs, false) { error("missing snapshot requested") })
        assertEquals(picture, privacy.fetchPicture(prefs, true) { picture })
    }

    @Test fun enablingTheLockWhileARequestRunsCannotRestoreItsPicture() = runBlocking {
        val fetching = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val request = async {
            val image = privacy.fetchPicture(prefs, true) {
                fetching.complete(Unit)
                release.await()
                picture
            }
            var posted: Notification? = null
            privacy.post(prefs) { locked ->
                posted = privacy.eventNotification(context, camera, event, 37, event.timestamp, image, locked)
            }
            checkNotNull(posted)
        }
        withTimeout(5_000) {
            fetching.await()
            privacy.setLock(prefs, true) {}
            release.complete(Unit)
            assertPrivate(request.await())
        }
    }
}

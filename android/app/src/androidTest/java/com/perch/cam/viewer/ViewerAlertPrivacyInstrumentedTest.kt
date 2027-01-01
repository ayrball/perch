package com.perch.cam.viewer

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import com.perch.cam.MainActivity
import com.perch.cam.data.SecretCipher
import kotlinx.coroutines.CancellationException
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
        repeat(2) { privacy.migrateLockedAlerts(prefs) { cleared++; true } }
        assertEquals(1, cleared)
        assertTrue(privacy.locked(prefs))
    }

    @Test fun upgradeLeavesUnlockedAlertsAlone() {
        privacy.migrateLockedAlerts(prefs) { throw AssertionError("Unexpected clear") }
        assertFalse(privacy.locked(prefs))
    }

    @Test fun interruptedUpgradeRetriesOnNextStart() {
        prefs.edit().putBoolean("unlock", true).apply()
        privacy.migrateLockedAlerts(prefs) { error("Interrupted") }
        var cleared = false
        privacy.migrateLockedAlerts(prefs) { cleared = true; true }
        assertTrue(cleared)
    }

    @Test fun partialEnrollmentKeepsPostsPrivateAndRetriesUntilComplete() {
        assertTrue(privacy.setLock(prefs, true) { true })
        assertTrue(privacy.setLock(prefs, false) { throw AssertionError() })
        assertFalse(privacy.setLock(prefs, true) {
            assertTrue(privacy.locked(prefs))
            privacy.clearCamera("Aa") { _, number ->
                if (number == privacy.ALERT_ID) throw SecurityException()
            }
        })
        privacy.post(prefs) { locked -> assertPrivate(build(locked)) }
        var attempts = 0
        repeat(3) {
            privacy.migrateLockedAlerts(prefs) { ++attempts == 2 }
        }
        assertEquals(2, attempts)
        assertTrue(privacy.locked(prefs))
    }

    @Test fun disablingLockStopsPendingRetry() {
        assertFalse(privacy.setLock(prefs, true) { throw SecurityException() })
        assertTrue(privacy.locked(prefs))
        assertTrue(privacy.setLock(prefs, false) { throw AssertionError() })
        privacy.migrateLockedAlerts(prefs) { throw AssertionError() }
        assertFalse(privacy.locked(prefs))
    }

    private val cipher = object : SecretCipher {
        override fun encrypt(plain: String) = "test:" + plain.reversed()
        override fun decrypt(stored: String) = stored.removePrefix("test:").reversed()
        override fun isEncrypted(stored: String) = stored.startsWith("test:")
    }

    private fun pending() = ViewerAlertPrivacy.PendingTags(prefs, cipher)

    private val noEncryption = object : SecretCipher by cipher {
        override fun encrypt(plain: String): String = throw SecurityException()
    }

    private fun failedRemoval(options: android.content.SharedPreferences, id: String, encryption: SecretCipher) {
        val result = privacy.removeCamera(options, id, encryption, { throw AssertionError("Unexpected removal") }) { _, _ ->
            throw SecurityException()
        }
        assertEquals(CameraStore.Removal.ALERTS_PENDING, result)
    }

    @Test fun interruptedCancellationKeepsCameraUntilBothAlertsClear() {
        for (stopAt in listOf(privacy.ALERT_ID, privacy.OFFLINE_ID)) {
            var paired = true
            val interruption = CancellationException("Interrupted")
            try {
                privacy.removeCamera(prefs, "camera", cipher, { paired = false; true }) { _, number ->
                    assertTrue(Thread.holdsLock(privacy))
                    if (number == stopAt) throw interruption
                }
                throw AssertionError("Cancellation did not propagate")
            } catch (failure: CancellationException) {
                assertTrue(interruption === failure)
            }
            assertTrue(paired)
        }
    }

    @Test fun removalRetriesBothAlertsBeforeEditingUnderPostLock() {
        val calls = mutableListOf<Int>()
        var paired = true
        val remove = {
            assertTrue(Thread.holdsLock(privacy))
            assertEquals(listOf(3002, 3003), calls)
            paired = false
            true
        }
        val blocked = privacy.removeCamera(prefs, "camera", cipher, remove) { _, number ->
            calls.add(number)
            if (number == 3002) throw SecurityException()
        }
        assertEquals(CameraStore.Removal.ALERTS_PENDING, blocked)
        assertEquals(listOf(3002, 3003), calls)
        assertTrue(paired)
        assertEquals(setOf("camera"), pending().ids)

        calls.clear()
        val result = privacy.removeCamera(prefs, "camera", cipher, remove) { _, number ->
            assertTrue(Thread.holdsLock(privacy))
            assertTrue(paired)
            calls.add(number)
        }
        assertEquals(CameraStore.Removal.REMOVED, result)
        assertTrue(pending().ids.isEmpty())
        privacy.post(prefs) {
            assertTrue(Thread.holdsLock(privacy))
            assertFalse(paired)
        }
    }

    @Test fun failedEncryptionKeepsTagUntilEncryptedRetryOrCancellation() {
        failedRemoval(prefs, "unsaved-camera", noEncryption)
        assertFalse(prefs.all.toString().contains("unsaved-camera"))
        assertTrue(privacy.cleanupPending(prefs))
        assertFalse(privacy.needsManualClear(prefs))
        assertEquals(setOf("unsaved-camera"), pending().ids)
        val calls = mutableListOf<Pair<String, Int>>()
        assertFalse(privacy.setLock(prefs, true) {
            privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { emptySequence() }, pending()) { tag, id ->
                calls.add(tag to id)
                if (id == 3002) throw SecurityException()
            }
        })
        assertEquals(listOf("unsaved-camera" to 3002, "unsaved-camera" to 3003), calls)
        assertFalse(prefs.all.toString().contains("unsaved-camera"))
        val restarted = object : android.content.SharedPreferences by prefs {}
        val recovered = ViewerAlertPrivacy.PendingTags(restarted, cipher)
        assertEquals(setOf("unsaved-camera"), recovered.ids)
        privacy.migrateLockedAlerts(restarted) {
            privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { emptySequence() }, recovered) { _, _ -> }
        }
        assertFalse(privacy.cleanupPending(restarted))
    }

    @Test fun lostTagRequiresManualConfirmationEvenAfterSuccessfulEmptyScans() {
        assertFalse(privacy.setLock(prefs, true) {
            privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { sequenceOf("lost-camera" to 3002) },
                ViewerAlertPrivacy.PendingTags(prefs, noEncryption)) { _, _ -> throw SecurityException() }
        })
        assertFalse(prefs.all.toString().contains("lost-camera"))
        // Same disk values with a fresh identity simulate loss of process memory.
        val restarted = object : android.content.SharedPreferences by prefs {}
        assertTrue(privacy.needsManualClear(restarted))
        repeat(2) {
            privacy.migrateLockedAlerts(restarted) {
                privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { emptySequence() },
                    ViewerAlertPrivacy.PendingTags(restarted, cipher)) { _, _ -> throw AssertionError() }
            }
            assertTrue(privacy.cleanupPending(restarted))
        }
        failedRemoval(restarted, "new-camera", noEncryption)
        assertTrue(privacy.needsManualClear(restarted))
        privacy.confirmManualClear(restarted)
        assertFalse(privacy.needsManualClear(restarted))
        assertTrue(privacy.cleanupPending(restarted))
        val calls = mutableListOf<Pair<String, Int>>()
        privacy.migrateLockedAlerts(restarted) {
            privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { emptySequence() },
                ViewerAlertPrivacy.PendingTags(restarted, noEncryption)) { tag, id -> calls.add(tag to id) }
        }
        assertEquals(listOf("new-camera" to 3002, "new-camera" to 3003), calls)
        assertFalse(privacy.cleanupPending(restarted))
        assertTrue(privacy.locked(restarted))
    }

    @Test fun unlockedRemovalSurvivesUntilEnrollmentEvenWhenSnoozed() {
        failedRemoval(prefs, "gone", cipher)
        assertFalse(privacy.locked(prefs))
        privacy.migrateLockedAlerts(prefs) { throw AssertionError() }
        assertEquals(setOf("gone"), pending().ids)
        assertFalse(prefs.all.toString().contains("gone"))
        val calls = mutableListOf<Pair<String, Int>>()
        assertTrue(privacy.setLock(prefs, true) {
            privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { emptySequence() }, pending()) { tag, id ->
                calls.add(tag to id)
            }
        })
        assertEquals(listOf("gone" to 3002, "gone" to 3003), calls)
        assertTrue(pending().ids.isEmpty())
    }

    @Test fun activeOnlyFailureSurvivesSnoozeAndSuccessDropsOnlyThatTag() {
        assertFalse(privacy.setLock(prefs, true) {
            privacy.clearAlerts({ AlertCameraIds(emptyList()) },
                { sequenceOf("first" to 3002, "second" to 3003, "backup" to 3001) }, pending()) { _, id ->
                if (id == 3003) throw SecurityException()
            }
        })
        assertEquals(setOf("first", "second"), pending().ids)
        assertFalse(prefs.all.toString().contains("first"))
        privacy.migrateLockedAlerts(prefs) {
            privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { emptySequence() }, pending()) { tag, _ ->
                if (tag == "second") throw SecurityException()
            }
        }
        assertEquals(setOf("second"), pending().ids)
        val calls = mutableListOf<Pair<String, Int>>()
        privacy.migrateLockedAlerts(prefs) {
            privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { emptySequence() }, pending()) { tag, id ->
                calls.add(tag to id)
            }
        }
        assertEquals(listOf("second" to 3002, "second" to 3003), calls)
        assertTrue(pending().ids.isEmpty())
        privacy.migrateLockedAlerts(prefs) { throw AssertionError() }
    }

    @Test fun unreadableRetryTagSurvivesWhileOtherAlertsClear() {
        failedRemoval(prefs, "hidden", cipher)
        val unavailable = object : SecretCipher by cipher {
            override fun decrypt(stored: String) = ""
        }
        val calls = mutableListOf<Pair<String, Int>>()
        assertFalse(privacy.setLock(prefs, true) {
            privacy.clearAlerts({ AlertCameraIds(listOf("known")) }, { emptySequence() },
                ViewerAlertPrivacy.PendingTags(prefs, unavailable)) { tag, id -> calls.add(tag to id) }
        })
        assertEquals(listOf("known" to 3002, "known" to 3003), calls)
        assertEquals(setOf("hidden"), pending().ids)
        privacy.migrateLockedAlerts(prefs) {
            privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { emptySequence() }, pending()) { tag, id ->
                calls.add(tag to id)
            }
        }
        assertEquals(listOf("hidden" to 3002, "hidden" to 3003), calls.drop(2))
        assertTrue(pending().ids.isEmpty())
    }

    @Test fun failedDecryptionCannotCompleteMigrationUntilStoreRecovers() {
        prefs.edit().putBoolean("unlock", true).apply()
        var attempts = 0
        repeat(3) {
            privacy.migrateLockedAlerts(prefs) {
                attempts++
                val snapshot = readCameraSnapshot("stored") { if (attempts == 1) "" else """{"cameras":[]}""" }
                privacy.clearAlerts({ snapshot.alerts }, { emptySequence() }, pending()) { _, _ -> throw AssertionError() }
            }
        }
        assertEquals(2, attempts)
        assertTrue(privacy.locked(prefs))
    }

    @Test fun failedRemovalRetriesEvenWhenSnoozedAndAbsentFromScan() {
        assertTrue(privacy.setLock(prefs, true) { true })
        failedRemoval(prefs, "gone", cipher)
        val calls = mutableListOf<Pair<String, Int>>()
        repeat(2) {
            privacy.migrateLockedAlerts(prefs) {
                privacy.clearAlerts({ AlertCameraIds(emptyList()) }, { emptySequence() }, pending()) { tag, id ->
                    calls.add(tag to id)
                }
            }
        }
        assertEquals(listOf("gone" to 3002, "gone" to 3003), calls)
        assertTrue(pending().ids.isEmpty())
        assertTrue(privacy.locked(prefs))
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
            true
        }
        privacy.setLock(prefs, false) { throw AssertionError("must keep current alerts") }
        assertFalse(privacy.locked(prefs))
        assertEquals(1, cleared)
    }

    @Test fun anExistingLockSettingIsRespectedWithoutFetchingASnapshot() = runBlocking {
        prefs.edit().putBoolean("unlock", true).apply()
        assertNull(privacy.fetchPicture(prefs, true) { error("private snapshot requested") })
        privacy.setLock(prefs, false) { throw AssertionError() }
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
            privacy.setLock(prefs, true) { true }
            release.complete(Unit)
            assertPrivate(request.await())
        }
    }
}

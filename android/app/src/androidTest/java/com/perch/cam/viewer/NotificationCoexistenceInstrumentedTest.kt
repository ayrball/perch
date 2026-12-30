package com.perch.cam.viewer

import android.app.Notification
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.PerchApp
import com.perch.cam.R
import com.perch.cam.NotificationSlot.BACKUP
import com.perch.cam.NotificationSlot.VIEWER_STATUS
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationCoexistenceInstrumentedTest {
    @Test fun viewerUpdatesAndCancellationLeaveBackupIndependent() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = PerchApp.CHANNEL_WATCHING_ID
        assumeTrue(manager.areNotificationsEnabled())
        assumeTrue(checkNotNull(manager.getNotificationChannel(channel)).importance != NotificationManager.IMPORTANCE_NONE)

        // One shared tag preserves ID collisions without touching real untagged notifications.
        val tag = "perch-test-${UUID.randomUUID()}"

        fun notification(title: String, ongoing: Boolean = false) =
            NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setOngoing(ongoing)
                .setSilent(true)
                .build()

        suspend fun awaitTitles(vararg expected: Pair<Int, String>) {
            withTimeout(5_000) {
                while (true) {
                    val titles = manager.activeNotifications.filter { it.tag == tag }.associate {
                        it.id to it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
                    }
                    if (titles.size == expected.size && titles == expected.toMap()) break
                    delay(50)
                }
            }
        }

        try {
            VIEWER_STATUS.post(context, notification("Test viewer", ongoing = true), tag)
            awaitTitles(VIEWER_STATUS.id to "Test viewer")
            BACKUP.post(context, notification("Test sign-in"), tag)
            awaitTitles(VIEWER_STATUS.id to "Test viewer", BACKUP.id to "Test sign-in")
            VIEWER_STATUS.post(context, notification("Test connected", ongoing = true), tag)
            awaitTitles(VIEWER_STATUS.id to "Test connected", BACKUP.id to "Test sign-in")
            VIEWER_STATUS.cancel(context, tag)
            awaitTitles(BACKUP.id to "Test sign-in")
            VIEWER_STATUS.post(context, notification("Test viewer", ongoing = true), tag)
            awaitTitles(VIEWER_STATUS.id to "Test viewer", BACKUP.id to "Test sign-in")
            BACKUP.cancel(context, tag)
            awaitTitles(VIEWER_STATUS.id to "Test viewer")
        } finally {
            VIEWER_STATUS.cancel(context, tag)
            BACKUP.cancel(context, tag)
        }
    }
}

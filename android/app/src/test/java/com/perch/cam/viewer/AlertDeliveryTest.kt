package com.perch.cam.viewer

import com.perch.cam.control.ControlApi
import com.perch.cam.control.ControlBackend
import com.perch.cam.control.ControlServer
import com.perch.cam.control.FakeBackend
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.ViewerAlerts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket

class AlertDeliveryTest {
    private val now = 1_700_000_000_000L
    private var seen = -1L
    private var mode = ViewerAlerts.ALL
    private var failure: Exception? = null
    private val notices = mutableListOf<Pair<Long, Int>>()
    private val noticeTimes = mutableListOf<Long>()
    private val viewerTime = now + 86_400_000
    private val alerts = AlertDelivery("cam-1", { seen }, { seen = it }, { mode }, { viewerTime }) { event, more, whenMs ->
        failure?.let { throw it }
        notices.add(event.id to more)
        noticeTimes.add(whenMs)
    }

    private fun event(id: Long, at: Long = now, kind: EventKind = EventKind.PERSON) =
        CameraEvent("cam-1", id, kind, "Visitor", "", at, false, ClipState.NONE, null, 0, false, null)

    @Test fun foreignEventsCannotNotifyOrAdvanceEitherCursorPath() {
        val foreign = event(8).copy(cameraId = "another")
        runBlocking { alerts.live(foreign) }
        assertThrows(IOException::class.java) {
            runBlocking { alerts.catchUp(now) { _, _ -> listOf(event(7), foreign) } }
        }
        assertEquals(-1L, seen)
        assertTrue(notices.isEmpty())
    }

    @Test fun notificationUsesViewerClockWithoutChangingRecordedTime() = runBlocking {
        val recorded = event(2, now - 40_000)
        seen = 1
        alerts.catchUp(now) { _, _ -> listOf(recorded) }
        alerts.live(event(3))
        assertEquals(listOf(viewerTime - 40_000, viewerTime), noticeTimes)
        assertEquals(now - 40_000, recorded.timestamp)
    }

    @Test fun rejectedLiveNotificationStaysUnseenUntilCatchUpSucceeds() = runBlocking {
        seen = 7
        failure = SecurityException()
        assertSame(failure, runCatching { alerts.live(event(8)) }.exceptionOrNull())
        assertEquals(7L, seen)
        failure = null
        alerts.catchUp(now + 1000) { _, _ -> listOf(event(8), event(7)) }
        alerts.live(event(8))
        assertEquals(listOf(8L to 0), notices)
        assertEquals(8L, seen)
    }

    @Test fun cancelledLiveNotificationCanBeDeliveredAfterReconnect() = runBlocking {
        seen = 7
        failure = CancellationException("picture interrupted")
        assertSame(failure, runCatching { alerts.live(event(8)) }.exceptionOrNull())
        assertEquals(7L, seen)
        failure = null
        alerts.catchUp(now + 1000) { _, _ -> listOf(event(8), event(7)) }
        alerts.live(event(8))
        assertEquals(listOf(8L to 0), notices)
        assertEquals(8L, seen)
    }

    @Test fun firstConnectIncludesNewEventsWhileFetchingWithoutReplayingHistory() = runBlocking {
        val batch = listOf(event(13, now + 25), event(12), event(11, now - 10))
        failure = IOException("notification unavailable")
        assertSame(failure, runCatching { alerts.catchUp(now) { _, _ -> batch } }.exceptionOrNull())
        assertEquals(-1L, seen)
        failure = null
        alerts.catchUp(now + 2000) { _, _ -> batch }
        alerts.live(event(12))
        alerts.live(event(13))
        assertEquals(listOf(13L to 1), notices)
    }

    @Test fun failedFirstHistoryRequestKeepsTheOriginalConnectionTime() = runBlocking {
        val failed = runCatching { alerts.catchUp(now) { _, _ -> throw IOException() } }
        assertTrue(failed.isFailure)
        alerts.catchUp(now + 60_000) { _, _ -> listOf(event(3, now - 10), event(4, now + 200)) }
        assertEquals(listOf(4L to 0), notices)
        assertEquals(4L, seen)
    }

    @Test fun lateOldSnapshotCannotHideNewerVisitorsAtStartupOrAfterReset() = runBlocking {
        for (last in listOf(-1L, 100L)) {
            seen = last
            notices.clear()
            alerts.catchUp(now) { _, _ ->
                listOf(event(8, now - 200), event(6, now + 100), event(7, now + 50))
            }
            assertEquals(listOf(6L to 1), notices)
            assertEquals(8L, seen)
            alerts.live(event(8, now - 200))
            assertEquals(1, notices.size)
        }
    }

    @Test fun ignoresOldHistoryAndRebasesAfterDatabaseReset() = runBlocking {
        alerts.catchUp(now) { _, _ -> listOf(event(91, now - 1000)) }
        assertEquals(91L, seen)
        alerts.catchUp(now) { _, _ -> listOf(event(2, now - 10)) }
        assertEquals(2L, seen)
        mode = ViewerAlerts.PEOPLE
        alerts.live(event(3, kind = EventKind.MOTION))
        assertEquals(3L, seen)
        assertTrue(notices.isEmpty())
        alerts.live(event(4))
        assertEquals(listOf(4L to 0), notices)
    }

    @Test fun noEventsIsDifferentFromAnUnsuccessfulHistoryRequest() = runBlocking {
        seen = 23
        assertTrue(runCatching { alerts.catchUp(now) { _, _ -> throw IOException() } }.isFailure)
        assertEquals(23L, seen)
        alerts.catchUp(now) { _, _ -> emptyList() }
        assertEquals(0L, seen)
        alerts.catchUp(now + 2000) { _, _ -> listOf(event(1)) }
        assertEquals(listOf(1L to 0), notices)
    }

    @Test fun cameraClockDrivesHistoryOnFreshAndReusedConnections() = runBlocking {
        val fake = FakeBackend()
        val cameraTime = fake.status().timestamp
        var calls = 0
        val backend = object : ControlBackend by fake {
            override suspend fun status() = fake.status().also { calls++ }
        }
        val port = ServerSocket(0).use { it.localPort }
        val connected = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = ControlServer(ControlApi(backend) { if (connected.get()) "viewer-test" else "rotated" }, port)
        fun disconnectViewer() {
            // A code update now drops only sessions that lost access.
            connected.set(false)
            try { server.dropViewers() } finally { connected.set(true) }
        }
        assertTrue(server.start())
        try {
            val client = CameraClient { PairedCamera("cam-1", "Porch", port, "viewer-test", listOf("127.0.0.1")) }
            seen = 4
            repeat(2) { round ->
                val id = 5L + round
                fake.eventList = listOf(AlertEvent(id, AlertType.PERSON, "Visitor", "", cameraTime - 500))
                withTimeout(10_000) {
                    client.watchEvents(onOpen = { timestamp ->
                        assertEquals(cameraTime, timestamp)
                        alerts.catchUp(timestamp, client::events)
                        disconnectViewer()
                    }, onEvent = { alerts.live(it) })
                }
                assertEquals(id, seen)
            }
            assertEquals(2, calls)
            assertEquals(listOf(5L to 0, 6L to 0), notices)
        } finally {
            server.stop()
        }
    }
}

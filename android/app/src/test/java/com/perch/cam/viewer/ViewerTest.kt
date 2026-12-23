package com.perch.cam.viewer

import com.perch.cam.control.ControlApi
import com.perch.cam.control.ControlServer
import com.perch.cam.control.FakeBackend
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.RecordMode
import com.perch.cam.data.ViewerAlerts
import com.perch.cam.util.MiniJson
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64

class PairingCodeTest {
    private val camera = PairedCamera("cam-1", "Haustür 🏠", 8080, "secret-token", listOf("192.168.1.5", "100.101.1.2"))

    private fun code(vararg changes: Pair<String, Any?>) = "perch1." + Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MiniJson.stringify(camera.toMap() + changes).toByteArray())

    @Test
    fun roundTripsAndSurvivesLineBreaks() {
        val code = PairingCode.encode(camera)
        assertEquals(camera, PairingCode.parse(code))
        assertEquals(camera, PairingCode.parse(" " + code.chunked(40).joinToString("\n") + "\n"))
    }

    @Test
    fun refusesAnythingIncompleteOrUnsafe() {
        val bad = listOf(
            "", "perch1.", "perch1.!!!", "https://example.com", code("v" to 2), code("id" to ""), code("token" to "short"),
            code("token" to "bad\r\nHeader: x"), code("port" to 0), code("port" to 70000), code("hosts" to emptyList<String>()),
            code("hosts" to listOf("evil.com/path?")), code("hosts" to listOf("a@b")), code("hosts" to List(9) { "10.0.0.$it" })
        )
        for (b in bad) assertNull(b, PairingCode.parse(b))
    }

    @Test
    fun theTokenIsNotInItsText() = assertFalse(camera.toString().contains("secret"))
}

/** The real client against the real server. */
class CameraClientTest {
    private val backend = FakeBackend()
    private var port = 0
    private lateinit var server: ControlServer

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        server = ControlServer(ControlApi(backend) { "secret-token" }, port).also { assertTrue(it.start()) }
    }

    @After
    fun tearDown() = server.stop()

    private fun client(vararg hosts: String = arrayOf("127.0.0.1"), id: String = "cam-1", token: String = "secret-token") =
        CameraClient(connectTimeoutMs = 500) { PairedCamera(id, "x", port, token, hosts.toList()) }

    @Test
    fun usesTheAddressThatAnswers() = runBlocking {
        val c = client("127.0.0.99", "no-such-host.invalid", "127.0.0.1")
        // 127.0.0.99 also reaches this machine on some systems, so only the result matters.
        assertEquals("Porch", c.status().name)
        assertTrue(c.url("/x")!!.endsWith(":$port/x"))
    }

    @Test
    fun refusesADifferentCameraOnTheSameAddress() = runBlocking {
        try {
            client(id = "other").status()
            fail("a different camera must not be shown")
        } catch (e: java.io.IOException) {
            assertEquals("A different camera answered", e.message)
        }
    }

    @Test
    fun reportsAWrongCode() = runBlocking {
        try {
            client(token = "wrong-token").status()
            fail()
        } catch (e: CameraHttpException) {
            assertEquals(401, e.status)
        }
    }

    @Test
    fun anOldCodeIsNotTriedUntilTheCameraBlocksThisPhone() = runBlocking {
        var token = "old-token"
        val c = CameraClient(connectTimeoutMs = 500) { PairedCamera("cam-1", "x", port, token, listOf("127.0.0.1")) }
        repeat(10) {
            try {
                if (it % 2 == 0) c.status() else c.events(0, 10)
                fail()
            } catch (e: CameraHttpException) {
                assertEquals("still says the code is old, attempt $it", 401, e.status)
            }
        }
        token = "secret-token" // scanned again
        assertEquals("Porch", c.status().name)
    }

    @Test
    fun loadsMoreEventsThanOnePage() = runBlocking {
        backend.eventList = (1200L downTo 1L).map { AlertEvent(id = it, type = AlertType.MOTION, title = "", description = "", timestamp = 1_000 + it / 2) }
        assertEquals(1200, client().events(0, 10_000).size)
    }

    @Test
    fun changesSettings() = runBlocking {
        val s = client().changeSettings(mapOf("cameraName" to "Garage", "recordMode" to "CONTINUOUS"))
        assertEquals("Garage", s.values.cameraName)
        assertEquals(RecordMode.CONTINUOUS, backend.perchSettings.recordMode)
    }

    @Test
    fun startsAndEndsLiveVideo() = runBlocking {
        val (answer, path) = client().openLive("v=0 offer")
        assertEquals("v=0 answer", answer)
        client().closeLive(path!!)
        assertEquals(listOf("s1"), backend.closedSessions)
    }
}

class AlertFilterTest {
    private fun event(id: Long, kind: EventKind, at: Long = 0, ongoing: Boolean = false, greeting: Boolean = false) =
        CameraEvent("c", id, kind, "", "", at, false, ClipState.NONE, null, 0, false, null, ongoing, greeting)

    @Test
    fun theChoiceDecidesWhatIsShown() {
        fun shown(choice: ViewerAlerts) = EventKind.entries.filter { AlertFilter.wants(event(1, it), choice) }
        assertEquals(EventKind.entries.toList(), shown(ViewerAlerts.ALL))
        assertEquals(listOf(EventKind.PERSON, EventKind.MESSAGE, EventKind.SYSTEM), shown(ViewerAlerts.PEOPLE))
        assertEquals(emptyList<EventKind>(), shown(ViewerAlerts.OFF))
    }

    @Test
    fun theSameVisitAndPerchsOwnGreetingAreNoNews() {
        assertEquals(false, AlertFilter.wants(event(1, EventKind.PERSON, ongoing = true), ViewerAlerts.ALL))
        assertEquals(false, AlertFilter.wants(event(1, EventKind.SYSTEM, greeting = true), ViewerAlerts.ALL))
    }

    @Test
    fun afterAPauseOnlyNewAndRecentEventsAreShown() {
        val now = 100 * 3_600_000L
        val events = listOf(event(9, EventKind.PERSON, now - 1_000), event(8, EventKind.PERSON, now - 7 * 3_600_000L), event(7, EventKind.PERSON, now - 2_000), event(10, EventKind.MOTION, now))
        assertEquals(listOf(9L, 10L), AlertFilter.missed(events, lastId = 7, ViewerAlerts.ALL, now).map { it.id })
    }
}

class DayTest {
    private val zone = ZoneId.of("America/New_York")
    private fun event(at: Long, kind: EventKind) =
        CameraEvent("c", at, kind, "", "", at, false, ClipState.NONE, null, 0, false, null)

    @Test
    fun daysFollowTheClockChange() {
        val hour = 3_600_000L
        fun length(d: LocalDate) = Day(d, zone).let { (it.to - it.from) / hour }
        assertEquals(24, length(LocalDate.of(2026, 12, 22)))
        assertEquals(23, length(LocalDate.of(2026, 3, 8)))
        assertEquals(25, length(LocalDate.of(2026, 11, 1)))
    }

    @Test
    fun bucketsByLocalHourAndLeavesOtherDaysOut() {
        val day = Day(LocalDate.of(2026, 12, 22), zone)
        val h = 3_600_000L
        val hours = day.hours(
            listOf(
                event(day.from, EventKind.MOTION), event(day.from + 18 * h, EventKind.PERSON), event(day.from + 18 * h + 1, EventKind.MOTION),
                event(day.to, EventKind.PERSON), event(day.from - 1, EventKind.PERSON), event(day.from + 5 * h, EventKind.SYSTEM)
            )
        )
        assertEquals(Day.Hour(1, false), hours[0])
        assertEquals(Day.Hour(2, true), hours[18])
        assertEquals(3, hours.sumOf { it.events })
    }
}

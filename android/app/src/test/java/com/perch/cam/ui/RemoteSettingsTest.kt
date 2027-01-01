package com.perch.cam.ui

import com.perch.cam.control.RemoteSettings
import com.perch.cam.data.PerchSettings
import com.perch.cam.viewer.AlertAccess
import com.perch.cam.viewer.CameraClient
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.CameraStatus
import com.perch.cam.viewer.LinkState
import com.perch.cam.viewer.PairedCamera
import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RemoteSettingsTest {
    private fun online(role: Any?, revision: Long = 0) = LinkState.Online(
        requireNotNull(CameraStatus.from(mapOf("cameraId" to "cam", "access" to role))), revision
    )

    private val owner = online("owner")
    private val states = MutableStateFlow<LinkState>(owner)
    private val revisions = MutableStateFlow(0L)
    private var pairedOwner = true
    private val saved = RemoteSettings(PerchSettings(cameraName = "Original"))
    private val greeting = SavedMessage("hello", "Greeting", "Hello")
    private val family = CameraClient.Family(emptyList(), listOf("History"))

    private fun session(
        read: suspend () -> RemoteSettings = { saved },
        write: suspend (Map<String, Any?>) -> RemoteSettings = { saved },
        messages: suspend () -> List<SavedMessage> = { listOf(greeting) },
        codes: suspend () -> CameraClient.Family = { family },
        revoke: suspend (String) -> Unit = {}
    ) = RemoteSettingsSession(states, revisions, revisions.value, { pairedOwner }, read, write, messages, codes, revoke)

    private suspend fun cancelled(action: suspend () -> Unit) {
        try {
            action()
            throw AssertionError("Owner action completed")
        } catch (_: CancellationException) { }
    }

    @Test fun onlyOnlineOwnerCanStartRequestsIncludingRetriesAndConfirmations() = runTest {
        var calls = 0
        val page = session(
            read = { calls++; saved }, write = { calls++; saved }, messages = { calls++; emptyList() },
            codes = { calls++; family }, revoke = { calls++ }
        )
        for (state in listOf(LinkState.Connecting, LinkState.Unreachable, LinkState.SignedOut,
            online("live"), online("clips"), online("unknown"), online(null), online(7), owner)) {
            states.value = state
            pairedOwner = state != owner
            assertFalse(page.online())
            page.load()
            cancelled { page.messages.refresh() }
            cancelled { page.change(mapOf("cameraNotifications" to false)) }
            cancelled { page.family("old-code") }
        }
        assertEquals(0, calls)
        assertNull(page.settings)
    }

    @Test fun everyRefusalClearsThePageAndStopsRetriesEvenWithCachedOwnerStatus() = runTest {
        for (status in listOf(401, 403)) for (source in listOf("settings", "change", "messages", "family", "revoke")) {
            var deny = false
            var attempts = 0
            fun check(name: String) {
                if (deny && name == source) {
                    attempts++
                    throw CameraHttpException(status)
                }
            }
            val page = session(
                read = { check("settings"); saved }, write = { check("change"); saved },
                messages = { check("messages"); listOf(greeting) },
                codes = { check("family"); family }, revoke = { check("revoke") }
            )
            page.load()
            page.messages.refresh()
            deny = true
            cancelled {
                when (source) {
                    "settings" -> page.load()
                    "change" -> page.change(mapOf("cameraName" to "Changed"))
                    "messages" -> page.messages.refresh()
                    "family" -> page.family()
                    else -> page.family("old-code")
                }
            }
            assertNull(page.settings)
            assertNull(page.messages.rows)
            assertFalse(page.messages.failed)
            assertFalse(page.allowed())
            page.load()
            cancelled { page.family("old-code") }
            assertEquals(1, attempts)
        }
    }

    @Test fun denialWinsOverPendingReadsWritesAndTheFollowUpAfterRevoke() = runTest {
        val ready = CompletableDeferred<Unit>()
        var familyReads = 0
        val page = session(
            read = { ready.await(); saved },
            write = { ready.await(); saved },
            messages = { ready.await(); listOf(greeting) },
            codes = { familyReads++; family },
            revoke = { ready.await() }
        )
        val jobs = listOf(
            launch(start = CoroutineStart.UNDISPATCHED) { page.load() },
            launch(start = CoroutineStart.UNDISPATCHED) { page.change(emptyMap()) },
            launch(start = CoroutineStart.UNDISPATCHED) { page.messages.refresh() },
            launch(start = CoroutineStart.UNDISPATCHED) { page.family("old-code") }
        )
        // Even if the UI misses the entire downgrade, the next owner poll has a new revision.
        revisions.value++
        assertFalse(session().online()) // The old poll cannot verify a newly opened page.
        states.value = online("owner", revisions.value)
        ready.complete(Unit)
        jobs.forEach { it.join(); assertTrue(it.isCancelled) }
        assertEquals(0, familyReads)
        assertNull(page.settings)
        assertNull(page.messages.rows)
        assertFalse(page.online())
        assertTrue(session().online())
    }

    @Test fun temporaryFailureRetriesButRetirementDuringBackoffStopsIt() = runTest {
        var calls = 0
        val page = session(read = { if (++calls == 1) throw IOException() else saved })
        page.load()
        assertEquals(2, calls)
        assertEquals(5_000L, testScheduler.currentTime)
        page.messages.refresh()
        states.value = LinkState.Unreachable
        assertEquals(saved, page.settings)
        assertEquals(listOf(greeting), page.messages.rows)
        states.value = owner
        val waiting = session(read = { calls++; throw IOException() })
        val job = launch(start = CoroutineStart.UNDISPATCHED) { waiting.load() }
        pairedOwner = false
        job.join()
        assertEquals(3, calls)
    }

    @Test fun familyAndGreetingRepliesCannotRefillThePageAfterARefusedChange() = runTest {
        val ready = CompletableDeferred<Unit>()
        val page = session(
            write = { throw CameraHttpException(403) },
            messages = { ready.await(); listOf(greeting) },
            codes = { ready.await(); family }
        )
        page.load()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { page.messages.refresh() }
        val history = launch(start = CoroutineStart.UNDISPATCHED) { page.family() }
        cancelled { page.change(mapOf("cameraNotifications" to true)) }
        ready.complete(Unit)
        pending.join()
        history.join()
        assertTrue(pending.isCancelled)
        assertTrue(history.isCancelled)
        assertNull(page.messages.rows)
        assertNull(page.settings)
    }

    @Test fun audioConfirmationFinishesBeforeAnotherEditOrRefreshCanReadOff() = runTest {
        val releaseAudio = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        var camera = saved.values
        val page = session(
            read = { calls.add("read"); RemoteSettings(camera) },
            write = { fields ->
                val field = fields.keys.single()
                calls.add(field)
                if (field == "recordAudio") releaseAudio.await()
                camera = (RemoteSettings.parse(fields) as RemoteSettings.Parsed.Valid).change(camera)
                RemoteSettings(camera)
            }
        )
        page.load()
        assertFalse(requireNotNull(page.settings).values.recordAudio)
        val audio = launch(start = CoroutineStart.UNDISPATCHED) { page.change(mapOf("recordAudio" to true)) }
        val name = launch(start = CoroutineStart.UNDISPATCHED) { page.change(mapOf("cameraName" to "Porch")) }
        val refresh = launch(start = CoroutineStart.UNDISPATCHED) { page.load() }
        assertEquals(listOf("read", "recordAudio"), calls)
        releaseAudio.complete(Unit)
        audio.join()
        name.join()
        refresh.join()
        assertEquals(listOf("read", "recordAudio", "cameraName", "read"), calls)
        assertTrue(camera.recordAudio)
        assertEquals("Porch", camera.cameraName)
        assertEquals(camera, page.settings?.values)
    }

    @Test fun refusedWriteCancelsWaitingEditBeforeItReachesCamera() = runTest {
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val page = session(write = { calls++; release.await(); throw CameraHttpException(403) })
        val first = launch(start = CoroutineStart.UNDISPATCHED) { page.change(mapOf("cameraName" to "Porch")) }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { page.change(mapOf("recordAudio" to true)) }
        release.complete(Unit)
        first.join()
        second.join()
        assertEquals(1, calls)
        assertTrue(second.isCancelled)
        assertNull(page.settings)
    }

    @Test fun disconnectAfterRevokeLeavesNoSubscriberAndRequiresAnExplicitListRetry() = runTest {
        for (next in listOf(owner, LinkState.SignedOut, online("clips"))) {
            states.value = owner
            var removals = 0
            var reads = 0
            val page = session(
                revoke = { removals++; states.value = LinkState.Unreachable },
                codes = { reads++; family }
            )
            val job = launch(start = CoroutineStart.UNDISPATCHED) { page.family("code") }
            assertEquals(0, states.subscriptionCount.value)
            assertTrue(job.isCancelled)
            assertEquals(1, removals)
            assertEquals(0, reads)
            states.value = next
            testScheduler.runCurrent()
            assertEquals(0, reads)
            if (next == owner) assertEquals(family, page.family())
            else cancelled { page.family() }
            assertEquals(1, removals)
            assertEquals(if (next == owner) 1 else 0, reads)
        }
    }

    @Test fun lateRefreshCannotOverwriteNewerChange() = runTest {
        val read = CompletableDeferred<RemoteSettings>()
        val changed = RemoteSettings(PerchSettings(cameraName = "New"))
        val page = session(read = { read.await() }, write = { changed })
        val job = launch(start = CoroutineStart.UNDISPATCHED) { page.load() }
        page.change(mapOf("cameraName" to "New"))
        read.complete(saved)
        job.join()
        assertEquals(changed, page.settings)
    }

    @Test fun neitherDestinationFollowsAnotherPairingWithTheSameId() = runTest {
        val access = AlertAccess("cam")
        var camera: PairedCamera? = PairedCamera("cam", "Camera", 8080, "synthetic", emptyList())
        fun link(pairing: AlertAccess) = CameraLink("cam", backgroundScope, access = pairing, camera = { camera })
        val original = link(access)
        val settings = Page.CameraSettings(access, 0)
        val recordings = Page.Recordings(access, 0)
        assertSame(original, settings.original(listOf(original)))
        assertSame(original, recordings.original(listOf(original)))
        val replacement = listOf(link(AlertAccess("cam")))
        assertNull(settings.original(replacement))
        assertNull(recordings.original(replacement))
        camera = camera!!.copy(token = "g" + "a".repeat(16) + "." + "b".repeat(32))
        assertSame(original, settings.original(listOf(original)))
        assertNull(recordings.original(listOf(original)))
        camera = null
        assertNull(settings.original(listOf(original)))
        assertNull(recordings.original(listOf(original)))
    }
}

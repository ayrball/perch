package com.perch.cam.ui

import com.perch.cam.viewer.AlertAccess
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.CameraStatus
import com.perch.cam.viewer.LinkState
import com.perch.cam.viewer.PairedCamera
import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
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

class RemoteMessagesTest {
    private val voice = SavedMessage("1", "Greeting", null, 2)
    private fun online(access: String) = LinkState.Online(
        requireNotNull(CameraStatus.from(mapOf("cameraId" to "cam", "access" to access)))
    )

    @Test fun onlyTheOriginalOwnerPairingCanShowThePage() = runTest {
        val access = AlertAccess("cam")
        val page = Page.Messages(access, 0)
        var camera: PairedCamera? = PairedCamera("cam", "Camera", 8080, "test-owner", emptyList())
        // No subscriptions to these links. The unit test only resolves the local pairing.
        fun link(grant: AlertAccess) = CameraLink("cam", backgroundScope, access = grant, camera = { camera })
        val original = link(access)
        assertSame(original, page.original(listOf(original)))
        assertNull(page.original(emptyList()))
        assertNull(page.original(listOf(link(AlertAccess("cam")))))
        camera = camera!!.copy(token = "g" + "a".repeat(16) + "." + "b".repeat(32))
        assertNull(page.original(listOf(original)))
        camera = null
        assertNull(page.original(listOf(original)))
    }

    @Test fun loadedListKeepsWatchingThroughOutageAndClosesOnDenial() = runTest {
        val owner = online("owner")
        for (denial in listOf(LinkState.SignedOut, online("live"), online("clips"), online("unknown"))) {
            val states = MutableStateFlow<LinkState>(owner)
            val player = VoicePlayer()
            var closed = 0
            var reads = 0
            val messages = MessageListState(player, { closed++ }) { reads++; listOf(voice) }
            messages.refresh()
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) { messages.watchAccess(states) }
            val key = if (denial == LinkState.SignedOut) voice.id else DRAFT_VOICE_KEY
            val playback = launch(start = CoroutineStart.UNDISPATCHED) {
                messages.playIfAllowed(key, recording = false) { awaitCancellation() }
            }
            for (next in listOf(LinkState.Unreachable, LinkState.Connecting, owner)) {
                states.value = next
                testScheduler.runCurrent()
                assertEquals(0, closed)
                assertEquals(listOf(voice), messages.rows)
                assertEquals(key, player.playing)
            }
            states.value = denial
            testScheduler.runCurrent()
            assertTrue(watcher.isCompleted)
            assertTrue(playback.isCancelled)
            assertNull(player.playing)
            assertNull(messages.rows)
            assertFalse(messages.shouldRetryRead)
            states.value = owner
            testScheduler.runCurrent()
            assertFalse(messages.canPlay(DRAFT_VOICE_KEY, recording = false))
            assertEquals(1, closed)
            assertEquals(1, reads)
        }
    }

    @Test fun refusalOnRefreshWinsEvenIfAnOlderReadFinishesLater() = runTest {
        val pending = CompletableDeferred<List<SavedMessage>>()
        var reads = 0
        var closed = 0
        val messages = MessageListState(onDenied = { closed++ }) {
            when (++reads) {
                1 -> listOf(voice)
                2 -> pending.await()
                3 -> throw IOException("offline")
                else -> throw CameraHttpException(401)
            }
        }
        messages.refresh()
        val old = launch(start = CoroutineStart.UNDISPATCHED) { messages.refresh() }
        messages.refresh()
        assertEquals(listOf(voice), messages.rows)
        assertEquals(0, closed)
        messages.refresh()
        assertNull(messages.rows)
        pending.complete(listOf(voice))
        old.join()
        assertNull(messages.rows)
        assertEquals(1, closed)
    }

    @Test fun refusedVoiceSaveClosesOnlyTheStandaloneViewer() = runTest {
        for (remote in listOf(false, true)) {
            val draft = VoiceDraft(byteArrayOf(1), 2)
            val messages = MessageListState(onDenied = if (remote) draft::dispose else null) { listOf(voice) }
            messages.refresh()
            draft.save(requireNotNull(draft.editor), messages, false, { error("Unexpected save") }) { _, _, _ ->
                throw CameraHttpException(403)
            }
            draft.reopen()
            assertEquals(remote, draft.editor == null)
            assertEquals(remote, messages.rows == null)
            assertEquals(!remote, messages.canPlay(voice.id, recording = false))
        }
    }
}

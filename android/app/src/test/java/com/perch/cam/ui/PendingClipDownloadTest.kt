package com.perch.cam.ui

import com.perch.cam.control.ControlApi
import com.perch.cam.control.ControlServer
import com.perch.cam.control.FakeBackend
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.PhoneRole
import com.perch.cam.viewer.AlertCameraIds
import com.perch.cam.viewer.CameraClient
import com.perch.cam.viewer.CameraLinks
import com.perch.cam.viewer.CameraListState
import com.perch.cam.viewer.CameraSnapshot
import com.perch.cam.viewer.CameraStatus
import com.perch.cam.viewer.ClipState
import com.perch.cam.viewer.LinkState
import com.perch.cam.viewer.PairedCamera
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.net.ServerSocket

class PendingClipDownloadTest {
    private val pending = PendingClipDownload<String, String>()

    @Test fun pickerCannotReuseAnIdenticalReaddedPairingOrSwitchRoles() {
        val camera = PairedCamera("front", "Door", 8080, "viewer-test", listOf("home"))
        val state = CameraListState(CameraSnapshot(listOf(camera), AlertCameraIds(listOf(camera.id))))
        val links = CameraLinks(state.snapshots, null) { _, _ -> }
        val link = links.forCameras().single()
        val viewer = PerchSettings(role = PhoneRole.VIEWER)
        val request = ClipDownloadRequest(link, 42, viewer.role)
        assertTrue(request.current(viewer))
        state.add(camera.copy(name = "Gate"), { _, _ -> }) {}
        assertTrue(request.current(viewer))
        state.edit({ emptyList() }) {}
        state.add(camera, { _, _ -> }) {}
        assertFalse(request.current(viewer))
        assertFalse(link.hasOwnerCode())
        state.edit({ emptyList() }) {}
        links.forCameras()

        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val self = CameraLinks.toThisPhone(camera.id, camera.name, camera.port, camera.token, scope)
            val local = viewer.copy(role = PhoneRole.CAMERA, cameraId = camera.id, controlToken = camera.token)
            val own = ClipDownloadRequest(self, 42, local.role)
            assertTrue(own.current(local))
            assertFalse(own.current(local.copy(controlToken = "changed")))
            assertFalse(own.current(viewer))
            assertFalse(ClipDownloadRequest(self, 42, viewer.role).current(viewer))
        } finally {
            scope.cancel()
        }
    }

    @get:Rule val files = TemporaryFolder()

    @Test fun replacingPairingDuringFirstWriteClosesAndDeletesPartialDownload() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val camera = PairedCamera("cam-1", "Door", port, "viewer-test", listOf("127.0.0.1"))
        val state = CameraListState(CameraSnapshot(listOf(camera), AlertCameraIds(listOf(camera.id))))
        val links = CameraLinks(state.snapshots, null) { _, _ -> }
        val viewer = PerchSettings(role = PhoneRole.VIEWER)
        val request = ClipDownloadRequest(links.forCameras().single(), 42, viewer.role)
        val clip = files.newFile("clip.mp4").apply { writeBytes(ByteArray(128 * 1024)) }
        val backend = FakeBackend().apply {
            clipList = listOf(RecordingItem(42, clip.path, clip.name, 20, clip.length()))
        }
        val server = ControlServer(ControlApi(backend) { camera.token }, port)
        val actions = mutableListOf<String>()
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                super.write(bytes, offset, length)
                actions.add("write")
                state.add(camera.copy(token = "replacement"), { _, _ -> }) {}
                state.add(camera, { _, _ -> }) {}
            }
            override fun close() { actions.add("close"); super.close() }
        }
        try {
            assertTrue(server.start())
            val failure = runCatching {
                request.transfer({ viewer }, { output }) { actions.add("delete") }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(output.size() > 0 && output.size() < clip.length())
            assertEquals(listOf("write", "close", "delete"), actions)
            assertFalse(request.current(viewer))
        } finally {
            server.stop()
            state.edit({ emptyList() }) {}
            links.forCameras()
        }
    }

    @Test fun clipFindsReopenedTunnelWithoutANewStatusEmission() = runTest {
        val status = requireNotNull(CameraStatus.from(mapOf("cameraId" to "front")))
        val states = MutableStateFlow<LinkState>(LinkState.Online(status))
        var route: CameraClient.Playback? = null
        var checks = 0
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            awaitClipPlayback(states, { true }) { checks++; route }
        }
        assertEquals(1, checks)
        route = CameraClient.Playback("http://127.0.0.1:9090/api/clips/42/video", emptyMap())
        states.value = LinkState.Online(status.copy())
        assertEquals(route, waiting.await())
        assertEquals(2, checks)
    }

    @Test fun clipRouteWaitStopsOnSignOutExpiryOrCancellation() = runTest {
        val online = LinkState.Online(requireNotNull(CameraStatus.from(mapOf("cameraId" to "front"))))
        val states = MutableStateFlow<LinkState>(online)
        var allowed = true
        var checks = 0
        fun waitForRoute() = async(start = CoroutineStart.UNDISPATCHED) {
            awaitClipPlayback(states, { allowed }) { checks++; null }
        }
        val refused = waitForRoute()
        states.value = LinkState.SignedOut
        assertNull(refused.await())
        states.value = online
        val expired = waitForRoute()
        allowed = false
        assertNull(expired.await())
        allowed = true
        waitForRoute().cancelAndJoin()
        assertEquals(3, checks)

        checks = 0
        assertNull(waitForRoute().await())
        assertEquals(61, checks) // Initial lookup plus at most 60 local retries.
    }

    @Test fun signedOutClipWaitsForVerifiedOnlineAccess() {
        val online = LinkState.Online(requireNotNull(CameraStatus.from(mapOf("cameraId" to "front"))))
        assertTrue(clipSignedOut(false, LinkState.SignedOut, refused = false))
        assertTrue(clipSignedOut(false, online, refused = true))
        assertTrue(clipSignedOut(true, LinkState.Unreachable, refused = false))
        assertTrue(clipSignedOut(true, LinkState.Connecting, refused = false))
        assertFalse(clipSignedOut(true, online, refused = false))
    }

    @Test fun recordingOnlyPromisesPlaybackWhilePaired() {
        assertEquals("This camera pairing is no longer available.",
            clipUnavailableMessage(ClipState.RECORDING, paired = false, family = true))
        assertTrue(clipUnavailableMessage(ClipState.RECORDING, paired = true, family = true).contains("It plays here"))
    }

    @Test fun rotationKeepsOriginalCameraAndClipUntilResumeAndUnlock() {
        val key = checkNotNull(pending.begin("front/42"))
        val restoredKey = checkNotNull(pending.waitingKey)
        assertEquals(key, restoredKey)
        assertNull(pending.begin("back/42"))
        assertTrue(pending.receive(restoredKey, "first.mp4"))
        assertNull(pending.waitingKey)
        assertNull(pending.take(resumed = false, locked = false))
        assertNull(pending.take(resumed = true, locked = true))
        assertTrue(pending.busy)
        assertNull(pending.begin("back/42"))
        assertFalse(pending.receive(key, "duplicate.mp4"))
        assertFalse(pending.receive(key, null))
        assertEquals("front/42" to "first.mp4", pending.take(resumed = true, locked = false))
        assertNull(pending.take(resumed = true, locked = false))
        assertFalse(pending.busy)
    }

    @Test fun abandonedResultAfterProcessDeathCannotClaimNewDownload() {
        val abandoned = checkNotNull(pending.begin("front/42"))
        val fresh = PendingClipDownload<String, String>()
        assertFalse(fresh.receive(abandoned, "unrelated.mp4"))
        assertFalse(fresh.busy)
        val key = checkNotNull(fresh.begin("back/42"))
        assertNotEquals(abandoned, key)
        assertFalse(fresh.receive(abandoned, "unrelated.mp4"))
        assertFalse(fresh.receive(abandoned, null))
        assertNull(fresh.take(resumed = true, locked = false))
        assertEquals(key, fresh.waitingKey)
        assertTrue(fresh.receive(key, "back.mp4"))
        assertEquals("back/42" to "back.mp4", fresh.take(resumed = true, locked = false))
    }

    @Test fun cancelledPickerCannotSupplyDestinationToRetry() {
        val first = checkNotNull(pending.begin("front/42"))
        assertFalse(pending.receive(first, null))
        assertFalse(pending.busy)
        val retry = checkNotNull(pending.begin("front/42"))
        assertNotEquals(first, retry)
        assertFalse(pending.receive(first, "old.mp4"))
        assertNull(pending.take(resumed = true, locked = false))
        assertTrue(pending.receive(retry, "new.mp4"))
        assertEquals("front/42" to "new.mp4", pending.take(resumed = true, locked = false))
    }
}

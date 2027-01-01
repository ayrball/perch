package com.perch.cam.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Test

class FamilyEventTest {
    private var camera = PairedCamera("cam", "Camera", 8080, "owner", listOf("home"))
    private val client = CameraClient { camera }

    private fun switchToFamily() {
        camera = camera.copy(token = "g" + "a".repeat(16) + "." + "b".repeat(32))
    }

    private fun legacyEvent(state: String) = requireNotNull(CameraEvent.from(camera.id, mapOf(
        "id" to 7L, "timestamp" to 900L, "type" to "PERSON", "hasSnapshot" to true,
        "clipState" to state, "clipId" to 42L, "clipStart" to 800L,
        "clipBackedUp" to true, "driveFileId" to "drive_42"
    )))

    @Test fun familyKeepsPlaybackAndRecordingWithoutBackupDetails() {
        switchToFamily()
        for (state in listOf("ready", "recording")) {
            val original = legacyEvent(state)
            val visible = original.forViewer(client.isFamily)
            assertEquals(original.copy(clipBackedUp = false, driveFileId = null), visible)
        }
    }

    @Test fun familyCannotDistinguishMissingDeletedOrDriveClips() {
        switchToFamily()
        for (state in listOf("drive_only", "deleted", "none")) {
            val visible = legacyEvent(state).forViewer(client.isFamily)
            assertEquals(ClipState.NONE, visible.clipState)
            assertNull(visible.clipId)
            assertEquals(0L, visible.clipStart)
            assertFalse(visible.clipBackedUp)
            assertNull(visible.driveFileId)
            assertTrue(visible.hasSnapshot)
        }
    }

    @Test fun changingCodeFiltersTheSameCachedOwnerEvent() {
        val cached = legacyEvent("drive_only")
        assertSame(cached, cached.forViewer(client.isFamily))
        assertEquals(ClipState.DRIVE_ONLY, cached.clipState)
        assertEquals("drive_42", cached.driveFileId)
        assertTrue(cached.clipBackedUp)

        switchToFamily()
        val visible = cached.forViewer(client.isFamily)
        assertEquals(ClipState.NONE, visible.clipState)
        assertNull(visible.driveFileId)
        assertFalse(visible.clipBackedUp)
    }

    @Test fun settingsRejectsCachedOwnerStatusImmediatelyAfterRePairing() {
        val cached = requireNotNull(CameraStatus.from(mapOf(
            "cameraId" to camera.id, "access" to "owner",
            "backup" to mapOf("state" to "connected", "pending" to 3L)
        )))
        assertEquals("owner", viewerAccess(cached.access, client.isFamily))
        switchToFamily()
        assertEquals("live", viewerAccess(cached.access, client.isFamily))
        assertEquals("live", viewerAccess(null, client.isFamily))
        assertEquals("clips", viewerAccess("clips", client.isFamily))
    }

    @Test fun familyRequiresExplicitClipAccess() {
        switchToFamily()
        for (reported in listOf("owner", "unknown", "live", "clips")) {
            val response = mapOf("cameraId" to camera.id, "access" to reported)
            val status = requireNotNull(CameraStatus.from(response, client.isFamily))
            assertEquals(if (reported == "clips") "clips" else "live", status.access)
        }
    }

    @Test fun oldStatusWaitingForTheStoreLockCannotChangeTheNewPairing() {
        val delayed = refreshPairing(camera.id, camera.token, "Old name", listOf("192.168.1.9"), "old.example")
        switchToFamily()
        camera = camera.copy(name = "Kitchen", hosts = listOf("192.168.1.8"), service = "new.example")
        assertSame(camera, delayed(listOf(camera)).single())
    }

    @Test fun matchingRefreshUpdatesOnlyTheRequestedCameraAndKeepsHostsWhenEmpty() {
        val other = camera.copy(id = "other")
        val hosts = listOf("192.168.1.8")
        val update = refreshPairing(camera.id, camera.token, "Kitchen", hosts, "new.example")
        val result = update(listOf(camera, other))
        assertEquals(camera.copy(name = "Kitchen", hosts = hosts, service = "new.example"), result.first())
        assertSame(other, result.last())

        val clearService = refreshPairing(camera.id, camera.token, "Kitchen", emptyList(), null)
        assertEquals(result.first().copy(service = null), clearService(result).first())
    }

    @Test fun linksKeepAddressAndNameUpdatesButResetStatusForEveryNewCode() {
        val paired = CameraListState(CameraSnapshot(listOf(camera), AlertCameraIds(listOf(camera.id))))
        val links = CameraLinks(paired.snapshots, null) { _, _ -> }
        fun update(): CameraLink {
            paired.add(camera, { _, _ -> }) {}
            return links.forCameras().single()
        }
        try {
            val owner = update()
            camera = camera.copy(name = "Kitchen", hosts = listOf("192.168.1.8"))
            assertSame(owner, update())
            assertEquals("Kitchen", owner.name)

            switchToFamily()
            val family = update()
            assertNotSame(owner, family)
            assertNotSame(owner.state, family.state)
            assertSame(LinkState.Connecting, family.state.value)
            assertTrue(family.client.isFamily)

            camera = camera.copy(token = "g" + "c".repeat(16) + "." + "d".repeat(32))
            val otherFamily = update()
            assertNotSame(family, otherFamily)
            camera = camera.copy(token = "owner")
            val newOwner = update()
            assertNotSame(otherFamily, newOwner)
            assertNotSame(owner, newOwner)
            assertFalse(newOwner.client.isFamily)
        } finally {
            paired.edit({ emptyList() }) {}
            links.forCameras()
        }
    }

    @Test fun skippedReplacementsCannotReviveAClientOrApplyLateStatus() {
        val original = camera.copy(hosts = listOf("127.0.0.1"), service = "https://one.example")
        val state = CameraListState(CameraSnapshot(listOf(original), AlertCameraIds(listOf(original.id))))
        val links = CameraLinks(state.snapshots, null) { _, _ -> }
        val late = requireNotNull(CameraStatus.from(mapOf(
            "cameraId" to original.id, "cameraName" to "Late", "hosts" to listOf("old")
        )))
        switchToFamily()
        // Simulate a slow collector. Only reconcile after the list looks exactly the same again.
        for (middle in listOf(original.copy(token = camera.token), original.copy(service = null), null)) {
            val before = state.snapshots.value
            val link = links.forCameras().single()
            val access = before.access.getValue(original.id)
            if (middle == null) state.edit({ emptyList() }) {} else state.add(middle, { _, _ -> }) {}
            assertNull(link.current)
            assertEquals("Camera", link.name)
            assertNull(link.client.token)
            assertTrue(link.client.isFamily)
            assertNull(link.client.awayServers())
            assertThrows(CancellationException::class.java) { runBlocking { link.client.status() } }

            state.add(original, { _, _ -> }) {}
            assertEquals(before.cameras, state.snapshots.value.cameras)
            assertNotSame(before, state.snapshots.value)
            assertNull(link.current)
            assertThrows(CancellationException::class.java) { runBlocking { link.client.settings() } }
            state.refresh(access, late) { fail("Saved an obsolete status") }
            assertEquals(original, state.snapshots.value.cameras.single())
            val replacement = links.forCameras().single()
            assertNotSame(link, replacement)
            assertSame(LinkState.Connecting, replacement.state.value)
            assertFalse(replacement.client.isFamily)
        }
        state.edit({ emptyList() }) {}
        assertTrue(links.forCameras().isEmpty())
    }

    @Test fun currentStatusFollowsDetailsAndServiceChangeRetiresTheLink() {
        val state = CameraListState(CameraSnapshot(listOf(camera), AlertCameraIds(listOf(camera.id))))
        val links = CameraLinks(state.snapshots, null) { _, _ -> }
        val link = links.forCameras().single()
        val access = requireNotNull(link.access)
        val status = requireNotNull(CameraStatus.from(mapOf(
            "cameraId" to camera.id, "cameraName" to "Porch", "hosts" to listOf("new")
        )))
        state.refresh(access, status.copy(cameraId = "other")) { fail("Wrong camera") }
        state.refresh(access, status) { assertTrue(Thread.holdsLock(ViewerAlertPrivacy)) }
        assertSame(link, links.forCameras().single())
        assertEquals("Porch", link.name)
        assertEquals(listOf("new"), link.current?.hosts)
        state.refresh(access, status.copy(name = "", hosts = emptyList(), service = "https://new.example")) {}
        assertNull(link.current)
        val replacement = links.forCameras().single()
        assertNotSame(link, replacement)
        assertEquals("Porch", replacement.name)
        assertEquals(listOf("new"), replacement.current?.hosts)
        state.edit({ emptyList() }) {}
        links.forCameras()
    }

    @Test fun disabledServiceUsesSavedHostsAndNeverPersistsAnUnreachablePairing() {
        val serviceOnly = camera.copy(token = "test-code", hosts = emptyList(), service = "https://old.example")
        val state = CameraListState(CameraSnapshot(listOf(serviceOnly), AlertCameraIds(listOf(camera.id))))
        val before = state.snapshots.value
        val access = before.access.getValue(camera.id)
        val disabled = requireNotNull(CameraStatus.from(mapOf("cameraId" to camera.id)))
        state.refresh(access, disabled) { fail("Lost the only route") }
        assertSame(before, state.snapshots.value)
        assertFalse(state.edit({ listOf(serviceOnly.copy(service = null)) }) { fail("Saved an invalid pairing") })

        val home = serviceOnly.copy(hosts = listOf("192.168.1.8"))
        state.add(home, { _, _ -> fail("Unexpected cleanup") }) {}
        var saved: String? = null
        state.refresh(access, disabled) { saved = it }
        assertNull(state.snapshots.value.resolve(access))
        val restored = readCameraSnapshot(requireNotNull(saved)) { it }
        assertTrue(restored.alerts.complete)
        assertEquals(home.copy(service = null), restored.cameras.single())
    }

    @Test fun familyIgnoresLegacyBackupStatusEvenWhenAccessIsMissing() {
        val response = mapOf("cameraId" to camera.id, "backup" to mapOf("state" to "connected", "pending" to 3L))
        val owner = requireNotNull(CameraStatus.from(response, client.isFamily))
        assertEquals("owner", owner.access)
        assertEquals("connected", owner.backupState)
        assertEquals(3, owner.backupQueue)

        switchToFamily()
        val family = requireNotNull(CameraStatus.from(response, client.isFamily))
        assertEquals("live", family.access)
        assertEquals("", family.backupState)
        assertEquals(0, family.backupQueue)
    }
}

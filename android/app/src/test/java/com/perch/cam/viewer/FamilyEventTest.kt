package com.perch.cam.viewer

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FamilyEventTest {
    private var camera = PairedCamera("cam", "Camera", 8080, "owner", emptyList())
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
        val paired = MutableStateFlow(listOf(camera))
        val links = CameraLinks(paired, null) { _, _, _, _, _ -> }
        fun update(): CameraLink {
            paired.value = listOf(camera)
            return links.forCameras(paired.value).single()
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
            links.forCameras(emptyList())
        }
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

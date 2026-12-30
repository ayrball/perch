package com.perch.cam.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.UUID

class QuietDiscardTest {
    @get:Rule val temp = TemporaryFolder()

    private val markers get() = File(temp.root, "markers")
    private val warnings = mutableListOf<String>()
    private val id = UUID(0L, 1L)

    private fun registry(
        root: () -> File = { markers },
        delete: (File) -> Boolean = { false }
    ) = QuietDiscard(root, { warnings.add(it) }, delete, { id })

    private fun clip() = temp.newFile("quiet.mp4").apply { writeText("private") }

    @Test fun registrationIsImmediateAndDeleteSuccessClearsSharedGuardWithoutMarkerIO() {
        val file = clip()
        val writer = registry(root = { error("Unexpected marker access") }, delete = File::delete)
        val reader = registry()
        writer.register(file)
        assertTrue(reader.excludes(file))
        assertTrue(file.isFile)
        writer.finish(file)
        assertFalse(file.exists())
        assertFalse(reader.excludes(file))
        assertFalse(markers.exists())
        assertTrue(warnings.isEmpty())
    }

    @Test fun registrationDuringMarkerLookupAlsoStopsRecovery() {
        val file = clip()
        val writer = registry(delete = File::delete)
        val reader = registry(root = {
            writer.register(file)
            markers
        })
        assertTrue(reader.excludes(file))
        writer.finish(file)
        assertFalse(registry().excludes(file))
    }

    @Test fun failedDeleteLeavesOnlyAnEmptyMarkerForTheExactPath() {
        val file = clip()
        val writer = registry()
        writer.register(file)
        writer.finish(file)
        val marker = writer.markerFor(file)
        assertTrue(marker.isFile)
        assertEquals(0L, marker.length())
        assertEquals(file.name, marker.name)
        assertEquals("private", file.readText())

        // A different marker root proves the process guard has been released.
        assertFalse(registry(root = { File(temp.root, "other") }).excludes(file))
        val reader = registry()
        assertTrue(reader.excludes(file))
        assertFalse(reader.excludes(file.copyTo(File(temp.newFolder(), file.name))))
        assertFalse(reader.excludes(temp.newFile("quiet-other.mp4")))
        assertEquals("private", file.readText())
    }

    @Test fun throwingDeleteAcceptsAnExistingEmptyMarker() {
        val file = clip()
        val writer = registry(delete = { throw SecurityException("private") })
        val marker = writer.markerFor(file)
        assertTrue(marker.parentFile!!.mkdirs())
        assertTrue(marker.createNewFile())
        writer.register(file)
        writer.finish(file)
        assertTrue(registry().excludes(file))
        assertTrue(marker.delete())
        assertFalse(registry().excludes(file))
        assertEquals(listOf("Could not delete quiet segment"), warnings)
    }

    @Test fun markerReadFailureSkipsRecoveryUntilStorageIsReadable() {
        val file = clip()
        val reader = registry(root = { throw IOException(file.absolutePath) })
        assertTrue(reader.excludes(file))
        assertEquals(listOf("Could not check quiet segment marker"), warnings)
        assertFalse(registry().excludes(file))
        assertEquals("private", file.readText())
    }

    @Test fun markerWriteFailureMovesOnlyTheQuietFileOutsideMp4Recovery() {
        val file = clip()
        markers.writeText("existing")
        val writer = registry()
        writer.register(file)
        writer.finish(file)
        assertFalse(file.exists())
        assertEquals("private", File(temp.root, "quiet-$id.discard").readText())
        assertEquals("existing", markers.readText())
        assertFalse(registry(root = { File(temp.root, "other") }).excludes(file))
        assertEquals(2, warnings.size)
    }

    @Test fun quarantineCollisionPreservesBothFilesAndSharedGuard() {
        val file = clip()
        val target = temp.newFile("quiet-$id.discard").apply { writeText("existing") }
        val writer = registry(root = { throw IOException(file.absolutePath) })
        writer.register(file)
        writer.finish(file)
        assertEquals("existing", target.readText())
        assertEquals("private", file.readText())
        assertTrue(registry().excludes(file))
        assertEquals(3, warnings.size)
        assertTrue(warnings.none { it.contains(file.name) })
    }
}

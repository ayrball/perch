package com.perch.cam.storage

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.camera.recordingOptions
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordingDao
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import com.perch.cam.data.VideoQuality
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

internal class InMemoryRecordingDao : RecordingDao {
    val rows = MutableStateFlow<List<RecordingItem>>(emptyList())
    private var nextId = 1L

    fun add(item: RecordingItem): RecordingItem {
        val saved = item.copy(id = nextId++)
        rows.value = rows.value + saved
        return saved
    }

    fun get(id: Long) = rows.value.first { it.id == id }
    private fun change(id: Long, f: (RecordingItem) -> RecordingItem) {
        rows.value = rows.value.map { if (it.id == id) f(it) else it }
    }

    override fun getAllRecordings(): Flow<List<RecordingItem>> = rows
    override suspend fun getRecordingsByStatus(status: UploadStatus) = rows.value.filter { it.uploadStatus == status }
    override suspend fun getLocalRecordings() = rows.value.filter { it.localAvailable }.sortedBy { it.createdAtTimestamp }
    override suspend fun countByStatus(status: UploadStatus) = rows.value.count { it.uploadStatus == status }
    override suspend fun getRecordingById(id: Long) = rows.value.firstOrNull { it.id == id }
    override suspend fun recordingsBetween(from: Long, to: Long) = error("not used by retention")
    override suspend fun forgetDriveCopies(existingIds: Set<String>, uploadedBefore: Long) = error("not used by retention")
    override suspend fun insertRecording(item: RecordingItem) = add(item).id
    override suspend fun updateRecording(item: RecordingItem) = change(item.id) { item }
    override suspend fun updateUploadStatus(id: Long, status: UploadStatus, driveId: String?) =
        change(id) { it.copy(uploadStatus = status, driveFileId = driveId) }
    override suspend fun retireUploadedCopies(driveId: String) {
        rows.update { items ->
            items.map {
                if (it.driveFileId == driveId && it.uploadStatus == UploadStatus.UPLOADED) {
                    it.copy(uploadStatus = UploadStatus.FAILED, driveFileId = null)
                } else it
            }
        }
    }
    override suspend fun resetStuckUploads() {
        rows.value = rows.value.map { if (it.uploadStatus == UploadStatus.UPLOADING) it.copy(uploadStatus = UploadStatus.PENDING) else it }
    }
    override suspend fun markLocalDeleted(id: Long) = change(id) { it.copy(localAvailable = false) }
    override suspend fun deleteHistoryOlderThan(olderThanTimestamp: Long) {
        rows.value = rows.value.filterNot { !it.localAvailable && it.createdAtTimestamp < olderThanTimestamp }
    }
    override suspend fun deleteRecording(item: RecordingItem) {
        rows.value = rows.value.filterNot { it.id == item.id }
    }
    override suspend fun allFilePaths(): Set<String> = rows.value.map { it.filePath }.toSet()
    override suspend fun localBytesUsed(): Long = rows.value.filter { it.localAvailable }.sumOf { it.fileSizeBytes }
    override fun getTotalStorageUsed(): Flow<Long?> = rows.map { l -> l.filter { it.localAvailable }.sumOf { it.fileSizeBytes } }
}

/**
 * Real files in a scratch directory, real PerchPreferences (restored afterwards), fake database.
 * Row sizes are declared in the database, so multi-hundred-MB "recordings" are just a number.
 */
@RunWith(AndroidJUnit4::class)
class RetentionManagerInstrumentedTest {

    private val mb = 1024L * 1024L
    private val gb = 1024L * mb
    private val now = System.currentTimeMillis()

    private lateinit var dir: File
    private lateinit var dao: InMemoryRecordingDao
    private lateinit var prefs: PerchPreferences
    private lateinit var originalSettings: PerchSettings
    private lateinit var manager: RetentionManager

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        dir = File(context.cacheDir, "retention-test-${System.nanoTime()}").apply { mkdirs() }
        dao = InMemoryRecordingDao()
        prefs = PerchPreferences(context)
        originalSettings = prefs.settingsFlow.value
        manager = RetentionManager(dao, prefs, dir)
    }

    @After
    fun tearDown() {
        prefs.updateSettings { originalSettings }
        dir.deleteRecursively()
    }

    private fun settings(f: (PerchSettings) -> PerchSettings) = prefs.updateSettings(f)

    private fun file(name: String, ageMs: Long = 0): File =
        File(dir, name).apply {
            writeText("video")
            if (ageMs > 0) setLastModified(now - ageMs)
        }

    private fun recording(
        name: String,
        status: UploadStatus,
        sizeMb: Long = 10,
        createdAt: Long = now,
        withFile: Boolean = true,
        driveFileId: String? = if (status == UploadStatus.UPLOADED) name.substringBeforeLast('.') else null
    ): RecordingItem {
        val f = if (withFile) file(name) else File(dir, name)
        return dao.add(
            RecordingItem(
                filePath = f.absolutePath, fileName = name, durationSeconds = 300,
                fileSizeBytes = sizeMb * mb, createdAtTimestamp = createdAt, uploadStatus = status,
                driveFileId = driveFileId
            )
        )
    }

    @Test
    fun cameraXHasItsOwnTimeLimitEvenWithoutStatusCallbacks() {
        val file = File(dir, "next.mp4")
        val fallback = StorageBudget.segmentPlan(VideoQuality.UHD, VideoQuality.FHD, 30)
        assertEquals(60_000L, recordingOptions(file, fallback.durationSeconds).durationLimitMillis)
        val regular = StorageBudget.segmentPlan(VideoQuality.QHD, VideoQuality.QHD, 30)
        assertEquals(1_800_000L, recordingOptions(file, regular.durationSeconds).durationLimitMillis)
    }

    @Test
    fun capped4KFileFitsWithoutDeletingTheLastUnbackedClip() = runBlocking {
        settings { it.copy(videoQuality = VideoQuality.UHD, segmentDurationMinutes = 30,
            maxStorageGb = 8, deleteAfterUpload = false) }
        val pending = recording("not-yet-backed-up.mp4", UploadStatus.PENDING)
        val volume = object : File(dir.absolutePath) {
            override fun getUsableSpace() = gb
        }
        val limited = RetentionManager(dao, prefs, volume)
        assertTrue(limited.ensureFreeSpace(StorageBudget.requiredFreeBytes(VideoQuality.UHD, 30)))
        assertTrue(File(pending.filePath).exists())
        assertTrue(dao.get(pending.id).localAvailable)
    }

    @Test
    fun impossibleReservationPreservesFootageEvenWithStaleIndexedSizes() = runBlocking {
        settings { it.copy(maxStorageGb = 8, deleteAfterUpload = false) }
        val pending = recording("only-local.mp4", UploadStatus.PENDING, sizeMb = 600)
        val volume = object : File(dir.absolutePath) {
            override fun getUsableSpace() = 2 * gb
        }
        val limited = RetentionManager(dao, prefs, volume)
        assertFalse(limited.ensureFreeSpace(StorageBudget.requiredFreeBytes(VideoQuality.QHD, 30)))
        assertTrue(File(pending.filePath).exists())
        // Index suggests 600 MiB can be reclaimed, but the fixture contains just five bytes.
        assertFalse(limited.ensureFreeSpace(2 * gb + mb))
        assertTrue(dao.get(pending.id).localAvailable)
        assertTrue(File(pending.filePath).exists())
    }

    @Test
    fun countsLaterUploadedFilesWhenTheFirstWasTruncated() = runBlocking {
        settings { it.copy(maxStorageGb = 8, deleteAfterUpload = false) }
        val first = recording("truncated.mp4", UploadStatus.UPLOADED, createdAt = now - 100)
        val second = recording("later.mp4", UploadStatus.UPLOADED)
        val pending = recording("pending.mp4", UploadStatus.PENDING, createdAt = now - 200)
        val volume = object : File(dir.absolutePath) {
            override fun getUsableSpace() = 2 * gb - File(first.filePath).length() - File(second.filePath).length()
        }
        assertTrue(RetentionManager(dao, prefs, volume).ensureFreeSpace(2 * gb))
        assertFalse(File(first.filePath).exists())
        assertFalse(File(second.filePath).exists())
        assertTrue(File(pending.filePath).exists())
    }

    @Test
    fun cleanupWaitsForTheRecorderToChooseItsActualFileSize() = runBlocking {
        settings { it.copy(videoQuality = VideoQuality.QHD, segmentDurationMinutes = 30,
            maxStorageGb = 8, deleteAfterUpload = false) }
        val pending = recording("only-copy.mp4", UploadStatus.PENDING, sizeMb = 600)
        val uploaded = recording("backed-up.mp4", UploadStatus.UPLOADED, sizeMb = 600)
        val target = StorageBudget.requiredFreeBytes(VideoQuality.QHD, 30)
        // Model available space without filling the emulator disk. Files and deletions are real.
        val volume = object : File(dir.absolutePath) {
            override fun getUsableSpace() = target - File(uploaded.filePath).length()
        }
        val limited = RetentionManager(dao, prefs, volume)
        assertEquals(0, limited.enforce().deletedFiles)
        assertTrue(limited.ensureFreeSpace(StorageBudget.requiredFreeBytes(VideoQuality.HD, 30)))
        assertTrue(File(uploaded.filePath).exists())
        settings { it.copy(videoQuality = VideoQuality.HD) }
        assertTrue(limited.ensureFreeSpace(StorageBudget.requiredFreeBytes(VideoQuality.QHD, 30)))
        assertFalse(File(uploaded.filePath).exists())
        assertTrue(File(pending.filePath).exists())
    }

    @Test
    fun retiresOnlyMatchingUploadedCopiesInOneCall() = runBlocking {
        val first = recording("first.mp4", UploadStatus.UPLOADED, driveFileId = "DriveId")
        val second = recording("second.mp4", UploadStatus.UPLOADED, driveFileId = "DriveId")
        val other = recording("other.mp4", UploadStatus.UPLOADED, driveFileId = "driveid")
        val pending = recording("pending.mp4", UploadStatus.PENDING, driveFileId = "DriveId")
        val calls = mutableListOf<String>()
        val guarded = object : RecordingDao by dao {
            override suspend fun getRecordingsByStatus(status: UploadStatus): List<RecordingItem> =
                error("Retirement must not load all uploaded rows")

            override suspend fun retireUploadedCopies(driveId: String) {
                calls.add(driveId)
                dao.retireUploadedCopies(driveId)
            }
        }

        RetentionManager.retireDriveCopy(guarded, "DriveId")

        assertEquals(listOf("DriveId"), calls)
        assertEquals(first.copy(uploadStatus = UploadStatus.FAILED, driveFileId = null), dao.get(first.id))
        assertEquals(second.copy(uploadStatus = UploadStatus.FAILED, driveFileId = null), dao.get(second.id))
        assertEquals(other, dao.get(other.id))
        assertEquals(pending, dao.get(pending.id))
    }

    @Test
    fun deletesUploadedCopiesOnlyWhenDriveIsConnectedAndTheOptionIsOn() = runBlocking {
        settings { it.copy(googleDriveConnected = true, googleDriveAccount = "a@b.c", deleteAfterUpload = true, maxStorageGb = 8) }
        val uploaded = recording("up.mp4", UploadStatus.UPLOADED)
        val pending = recording("pend.mp4", UploadStatus.PENDING)

        val result = manager.enforce()

        assertEquals(1, result.deletedFiles)
        assertFalse(File(uploaded.filePath).exists())
        assertFalse(dao.get(uploaded.id).localAvailable)
        assertTrue("not-yet-uploaded footage must survive", File(pending.filePath).exists())
        assertTrue(dao.get(pending.id).localAvailable)
    }

    @Test
    fun deleteAfterUploadKeepsLocalFileWhenDriveIdIsMissing() = runBlocking {
        settings { it.copy(googleDriveConnected = true, googleDriveAccount = "a@b.c", deleteAfterUpload = true, maxStorageGb = 8) }
        val onlyCopy = recording("forgotten.mp4", UploadStatus.UPLOADED, driveFileId = null)
        val volume = object : File(dir.absolutePath) {
            override fun getUsableSpace() = 4 * gb
        }

        assertEquals(0, RetentionManager(dao, prefs, volume).enforce().deletedFiles)
        assertTrue(File(onlyCopy.filePath).exists())
        assertTrue(dao.get(onlyCopy.id).localAvailable)
    }

    @Test
    fun keepsUploadedCopiesWhenDriveIsNotConnected() = runBlocking {
        settings { it.copy(googleDriveConnected = false, googleDriveAccount = "", deleteAfterUpload = true, maxStorageGb = 8) }
        val uploaded = recording("up.mp4", UploadStatus.UPLOADED)

        assertEquals(0, manager.enforce().deletedFiles)
        assertTrue(File(uploaded.filePath).exists())
    }

    // Give cap tests their declared logical lengths without writing gigabytes of data.
    private fun RecordingItem.withSparseLength() = apply {
        RandomAccessFile(filePath, "rw").use { it.setLength(fileSizeBytes) }
    }

    @Test
    fun staleSizeAloneCannotEvictTheOnlyCopyUnderTheLocalCap() = runBlocking {
        settings { it.copy(maxStorageGb = 1, deleteAfterUpload = false) }
        val pending = recording("short.mp4", UploadStatus.PENDING, sizeMb = 2_000)
        val volume = object : File(dir.absolutePath) {
            override fun getUsableSpace() = 4 * gb
        }
        assertEquals(0, RetentionManager(dao, prefs, volume).enforce().deletedFiles)
        assertTrue(File(pending.filePath).exists())
        assertTrue(dao.get(pending.id).localAvailable)
    }

    @Test
    fun overTheCapTheOldestFootageGoesFirstAndTheNewestSurvives() = runBlocking {
        settings { it.copy(googleDriveConnected = false, googleDriveAccount = "", maxStorageGb = 1) }
        val a = recording("a.mp4", UploadStatus.PENDING, sizeMb = 600, createdAt = now - 3000).withSparseLength()
        val b = recording("b.mp4", UploadStatus.PENDING, sizeMb = 600, createdAt = now - 2000).withSparseLength()
        val c = recording("c.mp4", UploadStatus.PENDING, sizeMb = 600, createdAt = now - 1000).withSparseLength()

        val result = manager.enforce()

        assertEquals(2, result.deletedFiles)
        assertFalse(File(a.filePath).exists())
        assertFalse(File(b.filePath).exists())
        assertTrue(File(c.filePath).exists())
        assertEquals(listOf(c.id), dao.rows.value.filter { it.localAvailable }.map { it.id })
    }

    @Test
    fun neverDeletesARecordingThatIsUploadingRightNow() = runBlocking {
        settings { it.copy(googleDriveConnected = false, googleDriveAccount = "", maxStorageGb = 1) }
        val uploading = recording("u.mp4", UploadStatus.UPLOADING, sizeMb = 2000).withSparseLength()

        manager.enforce()

        assertTrue(File(uploading.filePath).exists())
        assertTrue(dao.get(uploading.id).localAvailable)
    }

    @Test
    fun aRowWhoseFileDisappearedIsCorrectedButAnInFlightUploadIsLeftAlone() = runBlocking {
        settings { it.copy(maxStorageGb = 8) }
        val gone = recording("gone.mp4", UploadStatus.PENDING, withFile = false)
        val inFlight = recording("flying.mp4", UploadStatus.UPLOADING, withFile = false)

        manager.enforce()

        assertFalse(dao.get(gone.id).localAvailable)
        assertTrue(dao.get(inFlight.id).localAvailable)
    }

    @Test
    fun interruptedMotionDecisionNeverQueuesAnAutomaticUpload() = runBlocking {
        settings { it.copy(maxStorageGb = 8) }
        val age = TimeUnit.HOURS.toMillis(3)
        val undecided = file("PERCH_MOTION_20261101_120000_123_5f912f41-fab4-4210-a312-9719caa5fbcb.mp4", age)
        val normal = file("PERCH_20261101_120000_123_5f912f41-fab4-4210-a312-9719caa5fbca.mp4", age)
        manager.enforce()
        RetentionManager(dao, prefs, dir).enforce()
        assertEquals(normal.absolutePath, dao.getRecordingsByStatus(UploadStatus.PENDING).single().filePath)
        val local = dao.getRecordingsByStatus(UploadStatus.PRIVATE_LOCAL).single()
        assertEquals(undecided.absolutePath, local.filePath)
        assertTrue(local.localAvailable && local.recovered)
        assertEquals("video", undecided.readText())
    }

    @Test
    fun failedQuietDeletionStaysOutOfBackupAcrossRetentionInstances() = runBlocking {
        settings { it.copy(maxStorageGb = 8) }
        val markers = File(dir, "private-markers")
        val stale = TimeUnit.HOURS.toMillis(3)
        val quiet = file("quiet.mp4", ageMs = stale)
        val interrupted = file("quiet-2.mp4", ageMs = stale)
        val guard = QuietDiscard({ markers }, {}, delete = { false })
        guard.register(quiet)
        // The service and backup worker can start retention before the discard job runs.
        RetentionManager(dao, prefs, dir, markers).enforce()
        assertEquals(interrupted.absolutePath, dao.rows.value.single().filePath)
        guard.finish(quiet)
        val marker = guard.markerFor(quiet)
        assertTrue(marker.isFile)
        assertEquals(0L, marker.length())
        // A new manager must honor the marker after the in-memory guard clears.
        RetentionManager(dao, prefs, dir, markers).enforce()
        assertEquals("video", quiet.readText())
        assertEquals(interrupted.absolutePath, dao.getRecordingsByStatus(UploadStatus.PENDING).single().filePath)
        assertTrue(dao.rows.value.single().recovered)
    }

    @Test
    fun staleUnindexedSegmentsAreRecoveredNotDeleted() = runBlocking {
        settings { it.copy(maxStorageGb = 8) }
        val indexed = recording("indexed.mp4", UploadStatus.PENDING)
        File(indexed.filePath).setLastModified(now - TimeUnit.HOURS.toMillis(5))
        val staleOrphan = file("crashed.mp4", ageMs = TimeUnit.HOURS.toMillis(3))
        val emptyOrphan = File(dir, "empty.mp4").apply { createNewFile(); setLastModified(now - TimeUnit.HOURS.toMillis(3)) }
        val freshOrphan = file("recording-now.mp4", ageMs = TimeUnit.MINUTES.toMillis(5))
        val notVideo = file("notes.txt", ageMs = TimeUnit.HOURS.toMillis(9))

        manager.enforce()

        assertTrue("a cut-off segment may hold the only footage: keep it", staleOrphan.exists())
        val recovered = dao.rows.value.single { it.filePath == staleOrphan.absolutePath }
        assertTrue(recovered.recovered)
        assertEquals(UploadStatus.PENDING, recovered.uploadStatus)
        assertEquals(staleOrphan.length(), recovered.fileSizeBytes)

        assertFalse("an empty file carries nothing", emptyOrphan.exists())
        assertTrue("the segment currently being written must not be touched", freshOrphan.exists())
        assertTrue(dao.rows.value.none { it.filePath == freshOrphan.absolutePath })
        assertTrue(File(indexed.filePath).exists())
        assertTrue(notVideo.exists())

        manager.enforce()
        assertEquals("recovering twice must not duplicate rows", 1, dao.rows.value.count { it.filePath == staleOrphan.absolutePath })
    }

    @Test
    fun aFileWhoseRowSaysItIsGoneLocallyIsNotRecoveredAgain() = runBlocking {
        settings { it.copy(maxStorageGb = 8) }
        val f = file("uploaded.mp4", ageMs = TimeUnit.HOURS.toMillis(3))
        dao.add(
            RecordingItem(
                filePath = f.absolutePath, fileName = f.name, durationSeconds = 1, fileSizeBytes = 5,
                createdAtTimestamp = now, uploadStatus = UploadStatus.UPLOADED, driveFileId = "uploaded", localAvailable = false
            )
        )
        manager.enforce()
        assertEquals(1, dao.rows.value.size)
    }

    @Test
    fun ensureFreeSpaceReportsWhetherTheNextSegmentFits() = runBlocking {
        settings { it.copy(maxStorageGb = 8) }
        assertTrue(manager.ensureFreeSpace(1024L))
        assertFalse(manager.ensureFreeSpace(Long.MAX_VALUE / 2))
    }

    @Test
    fun prunesOnlyOldHistoryRowsWhoseFileIsGone() = runBlocking {
        settings { it.copy(maxStorageGb = 8) }
        val old = dao.add(
            RecordingItem(
                filePath = "/x/old.mp4", fileName = "old.mp4", durationSeconds = 1, fileSizeBytes = 1,
                createdAtTimestamp = now - TimeUnit.DAYS.toMillis(100), uploadStatus = UploadStatus.UPLOADED,
                driveFileId = "old", localAvailable = false
            )
        )
        val recent = dao.add(old.copy(id = 0, createdAtTimestamp = now - TimeUnit.DAYS.toMillis(10)))

        manager.enforce()

        assertEquals(listOf(recent.id), dao.rows.value.map { it.id })
    }

    @Test
    fun runningTwiceIsHarmless() = runBlocking {
        settings { it.copy(googleDriveConnected = false, googleDriveAccount = "", maxStorageGb = 1) }
        val a = recording("a.mp4", UploadStatus.PENDING, sizeMb = 900, createdAt = now - 2).withSparseLength()
        val b = recording("b.mp4", UploadStatus.PENDING, sizeMb = 900, createdAt = now - 1).withSparseLength()

        // Sparse files do not release their full logical size on disk.
        val volume = object : File(dir.absolutePath) {
            override fun getUsableSpace() = 966 * mb + if (File(a.filePath).exists()) 0L else a.fileSizeBytes
        }
        val limited = RetentionManager(dao, prefs, volume)

        val first = limited.enforce()
        val second = limited.enforce()

        assertEquals(1, first.deletedFiles)
        assertEquals(0, second.deletedFiles)
        assertFalse(File(a.filePath).exists())
        assertTrue(File(b.filePath).exists())
    }
}

package com.perch.cam.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

abstract class PerchDatabase {
    abstract fun recordingDao(): RecordingDao
    abstract fun alertDao(): AlertDao

    companion object {
        @Volatile
        private var INSTANCE: PerchDatabase? = null

        fun getDatabase(context: Context): PerchDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: NativePerchDatabase(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}

private class NativePerchDatabase(context: Context) : PerchDatabase() {

    private val dbHelper = DatabaseHelper(context)
    private val recordingDaoImpl = NativeRecordingDao(dbHelper)
    private val alertDaoImpl = NativeAlertDao(dbHelper)

    override fun recordingDao(): RecordingDao = recordingDaoImpl
    override fun alertDao(): AlertDao = alertDaoImpl

    private class DatabaseHelper(context: Context) :
        SQLiteOpenHelper(context, DATABASE_NAME, null, PerchMigrations.VERSION) {

        override fun onCreate(db: SQLiteDatabase) {
            PerchMigrations.CREATE_STATEMENTS.forEach(db::execSQL)
        }

        // SQLiteOpenHelper runs this inside a transaction, so a failed step rolls back cleanly.
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            PerchMigrations.statementsFor(oldVersion, newVersion).forEach(db::execSQL)
        }
    }
}

private const val LIST_LIMIT = 1000
/** A continuous camera can make 1,440 files a day, and events are matched over several days. */
internal const val CLIP_RANGE_LIMIT = 20_000
internal const val DATABASE_NAME = "perch_security.db"

private fun Cursor.toRecording() = RecordingItem(
    id = getLong(getColumnIndexOrThrow("id")),
    filePath = getString(getColumnIndexOrThrow("filePath")),
    fileName = getString(getColumnIndexOrThrow("fileName")),
    durationSeconds = getLong(getColumnIndexOrThrow("durationSeconds")),
    fileSizeBytes = getLong(getColumnIndexOrThrow("fileSizeBytes")),
    createdAtTimestamp = getLong(getColumnIndexOrThrow("createdAtTimestamp")),
    uploadStatus = enumOrDefault(getString(getColumnIndexOrThrow("uploadStatus")), UploadStatus.PENDING),
    driveFileId = getString(getColumnIndexOrThrow("driveFileId")),
    thumbnailPath = getString(getColumnIndexOrThrow("thumbnailPath")),
    hasMotion = getInt(getColumnIndexOrThrow("hasMotion")) == 1,
    hasFace = getInt(getColumnIndexOrThrow("hasFace")) == 1,
    localAvailable = getInt(getColumnIndexOrThrow("localAvailable")) == 1,
    recovered = getInt(getColumnIndexOrThrow("recovered")) == 1,
    startedAtTimestamp = getLong(getColumnIndexOrThrow("startedAtTimestamp"))
)

private fun RecordingItem.toValues() = ContentValues().apply {
    put("filePath", filePath)
    put("fileName", fileName)
    put("durationSeconds", durationSeconds)
    put("fileSizeBytes", fileSizeBytes)
    put("createdAtTimestamp", createdAtTimestamp)
    put("uploadStatus", uploadStatus.name)
    put("driveFileId", driveFileId)
    put("thumbnailPath", thumbnailPath)
    put("hasMotion", if (hasMotion) 1 else 0)
    put("hasFace", if (hasFace) 1 else 0)
    put("localAvailable", if (localAvailable) 1 else 0)
    put("recovered", if (recovered) 1 else 0)
    put("startedAtTimestamp", startedAtTimestamp)
}

internal fun SQLiteDatabase.containsRecordingPath(path: String): Boolean =
    rawQuery("SELECT 1 FROM recordings WHERE filePath = ? LIMIT 1", arrayOf(path)).use {
        it.moveToFirst()
    }

// Match RecordingItem.hasDriveCopy. GLOB alone stops at an embedded NUL.
// The explicit null check also makes NOT (...) true for missing IDs.
private const val VALID_DRIVE_ID = "(driveFileId IS NOT NULL AND length(driveFileId) BETWEEN 1 AND 200 " +
    "AND instr(driveFileId, char(0)) = 0 AND driveFileId NOT GLOB '*[^A-Za-z0-9_-]*')"

internal class NativeRecordingDao(private val dbHelper: SQLiteOpenHelper) : RecordingDao {

    private val generation = MutableStateFlow(0L)
    private val summary = MutableStateFlow(RecordingSummary(null, 0, 0, 0L))

    init {
        refreshFlow()
    }

    // Publish in query order. List rows can change even when the totals stay the same.
    @Synchronized
    private fun refreshFlow() {
        summary.value = readSummary()
        generation.value++
    }

    // Match RecordingItem.endedAt, including legacy rows and clips no longer on the phone.
    private fun readSummary(): RecordingSummary {
        val sql = """
            SELECT MAX(CASE WHEN startedAtTimestamp > 0 THEN startedAtTimestamp + durationSeconds * 1000
                            ELSE createdAtTimestamp END),
                   COUNT(CASE WHEN localAvailable = 1 AND uploadStatus IN (?, ?) THEN 1 END),
                   COUNT(CASE WHEN localAvailable = 1 AND (
                       uploadStatus IN (?, ?) OR (uploadStatus = ? AND NOT $VALID_DRIVE_ID)
                   ) THEN 1 END),
                   COALESCE(SUM(CASE WHEN localAvailable = 1 THEN fileSizeBytes END), 0),
                   COUNT(CASE WHEN uploadStatus = ? AND $VALID_DRIVE_ID THEN 1 END)
            FROM recordings
        """.trimIndent()
        val args = arrayOf(
            UploadStatus.PENDING.name, UploadStatus.UPLOADING.name,
            UploadStatus.FAILED.name, UploadStatus.PRIVATE_LOCAL.name, UploadStatus.UPLOADED.name,
            UploadStatus.UPLOADED.name
        )
        return dbHelper.readableDatabase.rawQuery(sql, args).use { c ->
            check(c.moveToFirst())
            RecordingSummary(
                lastEnded = if (c.isNull(0)) null else c.getLong(0),
                waiting = c.getInt(1),
                localOnly = c.getInt(2),
                bytes = c.getLong(3),
                uploaded = c.getInt(4)
            )
        }
    }

    override fun recordingSummary(): Flow<RecordingSummary> = summary.asStateFlow()

    private fun sumLocalBytes(): Long =
        dbHelper.readableDatabase
            .rawQuery("SELECT COALESCE(SUM(fileSizeBytes), 0) FROM recordings WHERE localAvailable = 1", null)
            .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    private fun query(sql: String, vararg args: String): List<RecordingItem> {
        val list = mutableListOf<RecordingItem>()
        dbHelper.readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) list.add(c.toRecording())
        }
        return list
    }

    override fun getAllRecordings(): Flow<List<RecordingItem>> = generation
        .map { query("SELECT * FROM recordings ORDER BY createdAtTimestamp DESC LIMIT $LIST_LIMIT") }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    override suspend fun getRecordingsByStatus(status: UploadStatus): List<RecordingItem> = withContext(Dispatchers.IO) {
        query("SELECT * FROM recordings WHERE uploadStatus = ? ORDER BY createdAtTimestamp ASC", status.name)
    }

    override suspend fun getLocalRecordings(): List<RecordingItem> = withContext(Dispatchers.IO) {
        query("SELECT * FROM recordings WHERE localAvailable = 1 ORDER BY createdAtTimestamp ASC")
    }

    override suspend fun countByStatus(status: UploadStatus): Int = withContext(Dispatchers.IO) {
        dbHelper.readableDatabase
            .rawQuery("SELECT COUNT(*) FROM recordings WHERE uploadStatus = ?", arrayOf(status.name))
            .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    override suspend fun availableRecordings(before: Long?, limit: Int): List<RecordingItem> = withContext(Dispatchers.IO) {
        require(limit in 1..101) // Up to 100 items plus one to detect another page.
        val cursor = if (before == null) "" else "id < ? AND "
        val sql = """
            SELECT * FROM recordings
            WHERE $cursor(localAvailable = 1 OR $VALID_DRIVE_ID)
            AND (uploadStatus <> '${UploadStatus.PRIVATE_LOCAL.name}' OR (
                recovered = 1 AND localAvailable = 1 AND driveFileId IS NULL
            ))
            ORDER BY id DESC LIMIT ?
        """.trimIndent()
        query(sql, *listOfNotNull(before?.toString(), limit.toString()).toTypedArray())
    }

    override suspend fun getRecordingById(id: Long): RecordingItem? = withContext(Dispatchers.IO) {
        query("SELECT * FROM recordings WHERE id = ? LIMIT 1", id.toString()).firstOrNull()
    }

    override suspend fun recordingsBetween(from: Long, to: Long): List<RecordingItem> = withContext(Dispatchers.IO) {
        // Rows from older builds have no start time, so it is worked out the way RecordingItem does.
        val start = "(CASE WHEN startedAtTimestamp > 0 THEN startedAtTimestamp ELSE createdAtTimestamp - durationSeconds * 1000 END)"
        // Durations are whole seconds, so a clip can be up to one second longer than its row says.
        query(
            "SELECT * FROM recordings WHERE $start < CAST(? AS INTEGER) AND $start + durationSeconds * 1000 + 1000 >= CAST(? AS INTEGER) " +
                "ORDER BY $start DESC, id DESC LIMIT $CLIP_RANGE_LIMIT",
            to.toString(), from.toString()
        )
    }

    override suspend fun forgetDriveCopies(existingIds: Set<String>, uploadedBefore: Long): Unit = withContext(Dispatchers.IO) {
        val gone = query(
            "SELECT * FROM recordings WHERE driveFileId IS NOT NULL AND createdAtTimestamp < CAST(? AS INTEGER)",
            uploadedBefore.toString()
        ).filter { it.driveFileId !in existingIds }
        if (gone.isEmpty()) return@withContext
        val values = ContentValues().apply { putNull("driveFileId") }
        gone.forEach { dbHelper.writableDatabase.update("recordings", values, "id = ?", arrayOf(it.id.toString())) }
        refreshFlow()
    }

    override suspend fun insertRecording(item: RecordingItem): Long = withContext(Dispatchers.IO) {
        val insertedId = dbHelper.writableDatabase
            .insertWithOnConflict("recordings", null, item.toValues(), SQLiteDatabase.CONFLICT_REPLACE)
        refreshFlow()
        insertedId
    }

    override suspend fun updateRecording(item: RecordingItem): Unit = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.update("recordings", item.toValues(), "id = ?", arrayOf(item.id.toString()))
        refreshFlow()
    }

    override suspend fun updateUploadStatus(id: Long, status: UploadStatus, driveId: String?): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put("uploadStatus", status.name)
            put("driveFileId", driveId)
        }
        dbHelper.writableDatabase.update("recordings", values, "id = ?", arrayOf(id.toString()))
        refreshFlow()
    }

    override suspend fun retireUploadedCopies(driveId: String): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put("uploadStatus", UploadStatus.FAILED.name)
            putNull("driveFileId")
        }
        val changed = dbHelper.writableDatabase.update(
            "recordings", values, "driveFileId = ? AND uploadStatus = ?",
            arrayOf(driveId, UploadStatus.UPLOADED.name)
        )
        if (changed > 0) refreshFlow()
    }

    override suspend fun resetStuckUploads(): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply { put("uploadStatus", UploadStatus.PENDING.name) }
        val changed = dbHelper.writableDatabase.update(
            "recordings", values, "uploadStatus = ?", arrayOf(UploadStatus.UPLOADING.name)
        )
        if (changed > 0) refreshFlow()
    }

    override suspend fun markLocalDeleted(id: Long): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply { put("localAvailable", 0) }
        dbHelper.writableDatabase.update("recordings", values, "id = ?", arrayOf(id.toString()))
        refreshFlow()
    }

    override suspend fun deleteHistoryOlderThan(olderThanTimestamp: Long): Unit = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete(
            "recordings", "localAvailable = 0 AND createdAtTimestamp < ?", arrayOf(olderThanTimestamp.toString())
        )
        refreshFlow()
    }

    override suspend fun deleteRecording(item: RecordingItem): Unit = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete("recordings", "id = ?", arrayOf(item.id.toString()))
        refreshFlow()
    }

    override suspend fun confirmRecordingPath(path: String): Boolean = withContext(Dispatchers.IO) {
        val found = dbHelper.readableDatabase.containsRecordingPath(path)
        // The insert may have committed before its UI refresh failed.
        if (found) {
            try {
                refreshFlow()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed UI reload must not prevent backup of a confirmed recording.
            }
        }
        found
    }

    override suspend fun allFilePaths(): Set<String> = withContext(Dispatchers.IO) {
        dbHelper.readableDatabase.rawQuery("SELECT filePath FROM recordings", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    override suspend fun localBytesUsed(): Long = withContext(Dispatchers.IO) { sumLocalBytes() }

    override fun getTotalStorageUsed(): Flow<Long?> = summary.map { it.bytes }.distinctUntilChanged()
}

internal class NativeAlertDao(private val dbHelper: SQLiteOpenHelper) : AlertDao {

    private val _alertsFlow = MutableStateFlow<List<AlertEvent>>(emptyList())

    init {
        refreshFlow()
    }

    private fun refreshFlow() {
        _alertsFlow.value = loadAllFromDb()
    }

    private fun loadAllFromDb(): List<AlertEvent> =
        query("SELECT * FROM alert_events ORDER BY timestamp DESC LIMIT $LIST_LIMIT")

    override suspend fun alertsBetween(from: Long, to: Long, limit: Int): List<AlertEvent> = withContext(Dispatchers.IO) {
        query(
            "SELECT * FROM alert_events WHERE timestamp >= CAST(? AS INTEGER) AND timestamp < CAST(? AS INTEGER) " +
                "ORDER BY timestamp DESC LIMIT CAST(? AS INTEGER)",
            from.toString(), to.toString(), limit.toString()
        )
    }

    override suspend fun getAlertById(id: Long): AlertEvent? = withContext(Dispatchers.IO) {
        query("SELECT * FROM alert_events WHERE id = CAST(? AS INTEGER)", id.toString()).firstOrNull()
    }

    private fun query(sql: String, vararg args: String): List<AlertEvent> {
        val list = mutableListOf<AlertEvent>()
        dbHelper.readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                list.add(
                    AlertEvent(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        type = enumOrDefault(c.getString(c.getColumnIndexOrThrow("type")), AlertType.MOTION),
                        title = c.getString(c.getColumnIndexOrThrow("title")),
                        description = c.getString(c.getColumnIndexOrThrow("description")),
                        timestamp = c.getLong(c.getColumnIndexOrThrow("timestamp")),
                        snapshotPath = c.getString(c.getColumnIndexOrThrow("snapshotPath")),
                        faceCount = c.getInt(c.getColumnIndexOrThrow("faceCount")),
                        confidence = c.getFloat(c.getColumnIndexOrThrow("confidence")),
                        visitorFileName = c.getString(c.getColumnIndexOrThrow("visitorFileName"))
                    )
                )
            }
        }
        return list
    }

    override fun getAllAlerts(): Flow<List<AlertEvent>> = _alertsFlow.asStateFlow()

    override fun getRecentAlerts(limit: Int): Flow<List<AlertEvent>> = _alertsFlow.map { list ->
        list.take(limit)
    }

    override suspend fun insertAlert(event: AlertEvent): Long = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put("type", event.type.name)
            put("title", event.title)
            put("description", event.description)
            put("timestamp", event.timestamp)
            put("snapshotPath", event.snapshotPath)
            put("faceCount", event.faceCount)
            put("confidence", event.confidence)
            put("visitorFileName", event.visitorFileName)
        }
        val insertedId = dbHelper.writableDatabase
            .insertWithOnConflict("alert_events", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        refreshFlow()
        insertedId
    }

    override suspend fun deleteAlert(event: AlertEvent): Unit = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete("alert_events", "id = ?", arrayOf(event.id.toString()))
        refreshFlow()
    }

    override suspend fun pruneOldAlerts(olderThanTimestamp: Long): Unit = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete("alert_events", "timestamp < ?", arrayOf(olderThanTimestamp.toString()))
        refreshFlow()
    }
}

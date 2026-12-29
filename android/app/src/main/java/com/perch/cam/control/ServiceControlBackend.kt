package com.perch.cam.control

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.perch.cam.backup.BackupStatusStore
import com.perch.cam.away.PerchService
import com.perch.cam.camera.CameraEngine
import com.perch.cam.camera.SegmentedRecorder
import com.perch.cam.data.AlertDao
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PerchSettings
import com.perch.cam.data.RecordingDao
import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus
import com.perch.cam.streaming.WhepAnswer
import com.perch.cam.streaming.WhepServer
import com.perch.cam.util.BatteryStatus
import com.perch.cam.util.LocalNetwork
import com.perch.cam.util.PermissionHelper
import com.perch.cam.voice.Greeter
import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.webrtc.PeerConnection
import java.io.File

/** Bridges the control API to the live camera, siren, settings and database. */
class ServiceControlBackend(
    private val context: Context,
    private val cameraEngine: CameraEngine,
    private val preferences: PerchPreferences,
    private val recordingDao: RecordingDao,
    private val alertDao: AlertDao,
    private val siren: SirenPlayer,
    private val battery: StateFlow<BatteryStatus>,
    private val whep: WhepServer,
    private val awayServers: (String) -> List<PeerConnection.IceServer>,
    private val greeter: Greeter,
    private val messageStore: MessageStore,
    private val scope: CoroutineScope
) : ControlBackend {

    private val backupStore = BackupStatusStore.get(context)
    private val recordingDir = SegmentedRecorder.recordingDirectory(context)

    // Counting rows on every 2 s poll is wasteful on a phone that never sleeps; cache briefly.
    private data class DbCounts(val usedBytes: Long, val pending: Int, val uploaded: Int, val at: Long)

    @Volatile
    private var cachedCounts: DbCounts? = null

    override fun accessHistory() = AccessHistory(context).rows()

    override fun revokeFamily(id: String): Boolean {
        var removed = false
        preferences.updateSettings { s ->
            val old = FamilyCode.decode(s.familyCodes)
            val keep = old.filterNot { it.id == id }
            removed = old.size != keep.size
            if (removed) s.copy(familyCodes = FamilyCode.encode(keep)) else s
        }
        return removed
    }

    override suspend fun status(): StatusSnapshot {
        val engine = cameraEngine.engineState.value
        val settings = preferences.settingsFlow.value
        val bat = battery.value
        val backup = backupStore.status.value
        val counts = counts()

        val backupState = when {
            !settings.googleDriveConnected -> "disconnected"
            backup.needsAuth -> "needs_auth"
            else -> "connected"
        }

        return StatusSnapshot(
            deviceName = Build.MODEL ?: "Android phone",
            cameraId = settings.cameraId,
            cameraName = settings.cameraName,
            hosts = LocalNetwork.addresses(),
            recordMode = settings.recordMode.name,
            savingClip = engine.isSavingClip,
            lastClipAt = recordingDao.getAllRecordings().first().firstOrNull()?.endedAt,
            viewers = whep.viewerCount.value,
            timestamp = System.currentTimeMillis(),
            recording = engine.isRecording,
            recordingSeconds = engine.currentRecordingSeconds,
            segmentMinutes = settings.segmentDurationMinutes,
            streaming = engine.isStreaming,
            streamState = engine.streamState.name,
            motion = engine.motionDetected,
            objects = engine.objects,
            flashlight = engine.isFlashlightOn,
            camera = if (engine.isFrontCamera) "front" else "back",
            videoQuality = (engine.actualQuality ?: settings.videoQuality).label,
            supportedQualities = engine.supportedQualities.map { it.label },
            paused = !settings.continuousRecording,
            night = engine.isNight,
            zoom = settings.zoom,
            exposure = settings.exposure,
            limits = cameraEngine.limits(),
            canHear = settings.viewersCanHear && PermissionHelper.hasAudioPermission(context),
            inCall = whep.callCount.value > 0,
            speaking = greeter.speaking.value,
            throttled = engine.isThermalThrottled,
            autoRestarts = engine.autoRestarts,
            lastAutoRestart = engine.lastAutoRestart,
            sirenActive = siren.active.value,
            battery = BatteryInfo(bat.levelPercentage, bat.isPluggedIn, bat.temperatureCelsius),
            storage = StorageInfo(
                usedBytes = counts.usedBytes,
                limitBytes = settings.maxStorageGb * 1024L * 1024L * 1024L,
                freeBytes = recordingDir.usableSpace
            ),
            backup = BackupInfo(
                state = backupState,
                account = settings.googleDriveAccount,
                autoUpload = settings.autoUpload,
                intervalMinutes = settings.uploadIntervalMinutes,
                pending = counts.pending,
                uploaded = counts.uploaded,
                quotaUsedBytes = backup.quotaUsedBytes,
                quotaTotalBytes = backup.quotaTotalBytes,
                issue = when {
                    backupState != "connected" || !settings.autoUpload -> null
                    backup.driveFull -> "full"
                    backup.lastError != null -> "failed"
                    else -> null
                }
            ),
            service = PerchService.of(settings)
        )
    }

    private suspend fun counts(): DbCounts {
        val now = SystemClock.elapsedRealtime()
        cachedCounts?.takeIf { now - it.at < COUNTS_TTL_MS }?.let { return it }
        val fresh = DbCounts(
            usedBytes = recordingDao.localBytesUsed(),
            pending = recordingDao.countByStatus(UploadStatus.PENDING) + recordingDao.countByStatus(UploadStatus.UPLOADING),
            uploaded = recordingDao.countByStatus(UploadStatus.UPLOADED),
            at = now
        )
        cachedCounts = fresh
        return fresh
    }

    override suspend fun events(limit: Int, from: Long, to: Long): List<AlertEvent> = alertDao.alertsBetween(from, to, limit)

    override suspend fun event(id: Long): AlertEvent? = alertDao.getAlertById(id)

    override suspend fun clips(from: Long, to: Long): List<RecordingItem> = recordingDao.recordingsBetween(from, to)

    override suspend fun recordings(before: Long?, limit: Int): List<RecordingItem> =
        recordingDao.availableRecordings(before, limit)

    override suspend fun clip(id: Long): RecordingItem? = recordingDao.getRecordingById(id)

    override fun currentClipStart(): Long? = cameraEngine.currentSegmentStart

    override fun settings() = preferences.settingsFlow.value.let {
        RemoteSettings(it, PermissionHelper.hasAudioPermission(context), it.googleDriveConnected)
    }

    override fun updateSettings(change: (PerchSettings) -> PerchSettings) = preferences.updateSettings(change)

    override fun adjustCamera(zoom: Float?, exposure: Int?): Boolean {
        if (!cameraEngine.isReady) return false
        val limits = cameraEngine.limits()
        preferences.updateSettings { s ->
            s.copy(
                zoom = zoom?.coerceIn(limits.minZoom, limits.maxZoom) ?: s.zoom,
                exposure = exposure?.coerceIn(limits.minExposure, limits.maxExposure) ?: s.exposure
            )
        }
        return true
    }

    override fun focusAt(x: Float, y: Float): Boolean = cameraEngine.focusAt(x, y)

    override fun restartCamera() = cameraEngine.restart()

    override fun messages(): List<SavedMessage> = messageStore.checkedMessages()
    override fun addTextMessage(text: String): SavedMessage? = messageStore.addText(text)
    override fun addVoiceMessage(name: String, audio: ByteArray, seconds: Int) = messageStore.addVoice(name, audio, seconds)
    override fun removeMessage(id: String): Boolean = messageStore.remove(id)
    override fun messageAudio(id: String): File? = messageStore.audio(id)

    override fun play(message: SavedMessage) { scope.launch { greeter.speak(message) } }

    override fun visitorMessage(event: AlertEvent): File? =
        event.takeIf { it.type == AlertType.MESSAGE }?.let {
            Greeter.visitorMessage(context, it.timestamp, it.visitorFileName)
        }

    override suspend fun openLive(offerSdp: String, away: Boolean): WhepAnswer =
        whep.open(offerSdp, if (away) awayServers("") else null)

    override suspend fun familyLive(offerSdp: String, token: String, away: Boolean): WhepAnswer =
        whep.open(offerSdp, if (away) awayServers(token) else null, familyToken = token)

    override suspend fun closeLive(sessionId: String): Boolean = whep.close(sessionId)

    override fun setFlashlight(on: Boolean?): Boolean =
        cameraEngine.setFlashlight(on ?: !cameraEngine.engineState.value.isFlashlightOn)

    override fun startSiren(seconds: Int) = siren.start(seconds)

    override fun stopSiren() = siren.stop()

    override fun flipCamera() = cameraEngine.switchCamera()

    private companion object {
        const val COUNTS_TTL_MS = 5_000L
    }
}

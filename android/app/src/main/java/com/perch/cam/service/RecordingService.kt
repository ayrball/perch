package com.perch.cam.service

import com.perch.cam.away.AwayHost
import com.perch.cam.away.PerchService
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.perch.cam.MainActivity
import com.perch.cam.PerchApp
import com.perch.cam.R
import com.perch.cam.backup.BackupScheduler
import com.perch.cam.camera.CameraEngine
import com.perch.cam.camera.SegmentedRecorder
import com.perch.cam.control.AssetPages
import com.perch.cam.control.ControlApi
import com.perch.cam.control.ControlServer
import com.perch.cam.control.ServiceControlBackend
import com.perch.cam.control.SirenPlayer
import com.perch.cam.control.toJsonMap
import com.perch.cam.data.PerchPreferences
import com.perch.cam.detection.AlertManager
import com.perch.cam.receiver.HandsFree
import com.perch.cam.receiver.ResumeNotifier
import com.perch.cam.receiver.optionalNotification
import com.perch.cam.storage.RetentionManager
import com.perch.cam.streaming.FrameFanOut
import com.perch.cam.streaming.StreamConfig
import com.perch.cam.streaming.StreamState
import com.perch.cam.streaming.WebRTCPublisher
import com.perch.cam.streaming.WhepServer
import com.perch.cam.util.MiniJson
import com.perch.cam.voice.Greeter
import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.Speaker
import com.perch.cam.voice.SpeakerVolume
import com.perch.cam.util.BatteryMonitor
import com.perch.cam.util.BatteryStatus
import com.perch.cam.util.PermissionHelper
import com.perch.cam.util.WakeLockManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import com.perch.cam.control.FamilyCode
import com.perch.cam.control.AccessHistory
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class RecordingService : Service() {

    private val tag = "Perch:RecordingService"
    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var wakeLockManager: WakeLockManager
    private lateinit var batteryMonitor: BatteryMonitor
    private lateinit var backupScheduler: BackupScheduler
    private lateinit var segmentedRecorder: SegmentedRecorder
    private lateinit var alertManager: AlertManager
    private lateinit var preferences: PerchPreferences
    private lateinit var retention: RetentionManager
    private lateinit var publisher: WebRTCPublisher
    private lateinit var siren: SirenPlayer
    private lateinit var whep: WhepServer
    private lateinit var volume: SpeakerVolume
    private lateinit var speaker: Speaker
    private lateinit var messages: MessageStore
    private lateinit var greeter: Greeter
    private val serviceLifecycleOwner = ServiceLifecycleOwner()
    lateinit var cameraEngine: CameraEngine
        private set
    private lateinit var startup: CameraStartup
    internal val cameraStatus get() = startup.status
    val battery get() = batteryMonitor.status
    val viewerCount get() = whep.viewerCount

    @Volatile private var controlServer: ControlServer? = null
    private val familyHosts = FamilyHosts(
        start = { address, token, port -> AwayHost(this, address, token, port).also { it.start() } },
        stop = { host -> host.stop() }
    )
    @Volatile private var awayHost: AwayHost? = null
    private var timerJob: Job? = null
    private var serviceStartTime = 0L
    @Volatile private var foregroundStarted = false
    @Volatile private var reclaimCamera = false
    private lateinit var heartbeat: Heartbeat

    inner class LocalBinder : Binder() {
        fun getService(): RecordingService = this@RecordingService

        /**
         * Called (on the main thread) when the service has shut itself down. A bound client keeps
         * a stopped service alive, so the Activity must unbind when it hears this.
         */
        fun setOnShutdown(listener: (() -> Unit)?) {
            onShutdownListener = listener
        }
    }

    private var onShutdownListener: (() -> Unit)? = null

    override fun onBind(intent: Intent): IBinder? {
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(tag, "RecordingService onCreate")

        val database = PerchApp.instance.database
        preferences = PerchPreferences(this)
        wakeLockManager = WakeLockManager(this)
        backupScheduler = BackupScheduler(this)
        segmentedRecorder = SegmentedRecorder(this, backupScheduler)
        alertManager = AlertManager(this, database.alertDao(), preferences) { event ->
            if (!event.isOngoing && event.type != com.perch.cam.data.AlertType.GREETING && preferences.settingsFlow.value.awayEnabled) {
                serviceScope.launch(Dispatchers.IO) {
                    try { com.perch.cam.push.PushAlerts.wake(this@RecordingService) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { Log.w(tag, "Push alert could not be sent") }
                }
            }
            controlServer?.announce(MiniJson.stringify(event.toJsonMap()))
        }
        heartbeat = Heartbeat(this)
        cameraEngine = CameraEngine(this, segmentedRecorder, alertManager, preferences)
        startup = CameraStartup(preferences.settingsFlow, cameraEngine.engineState)
        retention = RetentionManager(database.recordingDao(), preferences, SegmentedRecorder.recordingDirectory(this))
        publisher = WebRTCPublisher(this, serviceScope)
        siren = SirenPlayer(this)

        whep = WhepServer(this) {
            preferences.settingsFlow.value.viewersCanHear && PermissionHelper.hasAudioPermission(this)
        }
        volume = SpeakerVolume(this) { preferences.settingsFlow.value.speakerVolume }
        speaker = Speaker(this, volume) { whep.callSession.value }
        messages = MessageStore.of(this)
        greeter = Greeter(this, serviceScope, preferences, messages, speaker, alertManager) {
            siren.active.value || whep.callCount.value > 0
        }
        cameraEngine.onPeople = greeter::onPeople
        cameraEngine.frameSink = FrameFanOut(whep, publisher)
        serviceLifecycleOwner.start()
        cameraEngine.initialize(serviceLifecycleOwner, null)

        batteryMonitor = BatteryMonitor(this) { status: BatteryStatus ->
            // A hot phone sheds work: lower analysis rate, 720p recording and a slower stream.
            cameraEngine.setThermalThrottle(status.isOverheating)
            val fps = if (status.isOverheating) HOT_STREAM_FPS else StreamConfig.DEFAULT_FPS
            publisher.setFrameRateLimit(fps)
            whep.setFrameRateLimit(fps)
        }
        batteryMonitor.start()

        observeSettings()
        startRetentionLoop()
        serviceScope.launch(Dispatchers.IO) {
            com.perch.cam.detection.SoundMonitor(this@RecordingService).run({
                val s = preferences.settingsFlow.value
                foregroundStarted && s.continuousRecording && !s.recordAudio && !s.takeMessages &&
                    !siren.active.value && !greeter.speaking.value && whep.callCount.value == 0 &&
                    !batteryMonitor.status.value.isOverheating && PermissionHelper.hasAudioPermission(this@RecordingService)
            }) { label ->
                cameraEngine.keepEventClip()
                alertManager.onSound(label)
            }
        }
    }

    private fun observeSettings() {
        serviceScope.launch {
            publisher.status.collect { cameraEngine.onStreamStateChanged(it.state) }
        }

        // Live stream follows the settings: toggling it on the dashboard or in Settings starts/stops it.
        serviceScope.launch {
            preferences.settingsFlow
                .map { Triple(it.streamingEnabled, it.streamWhipUrl.trim(), it.streamCredential) }
                .distinctUntilChanged()
                .collect { (enabled, url, token) ->
                    if (enabled && url.isNotEmpty()) {
                        publisher.start(StreamConfig(whipUrl = url, credential = token))
                        if (cameraEngine.engineState.value.isThermalThrottled) {
                            publisher.setFrameRateLimit(HOT_STREAM_FPS)
                        }
                    } else {
                        publisher.stop()
                    }
                }
        }

        // Remote control API: only listens while enabled; token changes apply without a restart.
        serviceScope.launch {
            preferences.settingsFlow
                .map { it.controlServerEnabled to it.controlPort }
                .distinctUntilChanged()
                .collect { (enabled, port) -> applyControlServer(enabled, port) }
        }

        // Viewers on other networks. A new code or port needs a new connection to the service.
        serviceScope.launch {
            preferences.settingsFlow
                .map { s -> PerchService.of(s)?.takeIf { s.controlToken.isNotBlank() }?.let { Triple(it, s.controlToken, s.controlPort) } }
                .distinctUntilChanged()
                .collect { wanted ->
                    awayHost?.stop()
                    awayHost = wanted?.let { (service, token, port) -> AwayHost(this@RecordingService, service, token, port).also { it.start() } }
                }
        }

        serviceScope.launch {
            preferences.settingsFlow.map { Triple(PerchService.of(it), it.controlPort, it.familyCodes) }
                .distinctUntilChanged().collect { (address, port, codes) ->
                    familyHosts.update(address, port, FamilyCode.decode(codes).map { it.token }.toSet())
                }
        }
        serviceScope.launch {
            preferences.settingsFlow.map { it.familyCodes }.distinctUntilChanged().drop(1).collect { codes ->
                whep.closeRevokedFamily(FamilyCode.decode(codes).map { it.token }.toSet())
                controlServer?.dropViewers()
            }
        }

        // A new access code signs everybody out, including those watching right now.
        serviceScope.launch {
            preferences.settingsFlow.map { it.controlToken }.distinctUntilChanged().drop(1).collect {
                whep.closeAll()
                controlServer?.dropViewers()
            }
        }

        // Stop earlier playback, but let the owner request playback during this call.
        serviceScope.launch {
            volume.followCalls(whep.callSession, speaker::onCallStarted) { updateNotification() }
        }

        // Muting takes effect for those who listen now, too.
        serviceScope.launch {
            preferences.settingsFlow.map { it.viewersCanHear }.distinctUntilChanged().drop(1).collect { whep.closeCalls() }
        }

        // The "Silence siren" action must appear as soon as the siren starts.
        serviceScope.launch {
            siren.active.drop(1).collect { updateNotification() }
        }

        // Backup jobs track the connection and network settings.
        serviceScope.launch {
            preferences.settingsFlow
                .map { listOf(it.googleDriveConnected, it.autoUpload, it.wifiOnly, it.uploadIntervalMinutes) }
                .distinctUntilChanged()
                .collect {
                    val s = preferences.settingsFlow.value
                    if (s.googleDriveConnected && s.autoUpload) {
                        backupScheduler.schedulePeriodicBackup()
                    } else {
                        backupScheduler.cancelAllBackups()
                    }
                }
        }
    }

    private fun applyControlServer(enabled: Boolean, port: Int) {
        controlServer?.stop()
        controlServer = null
        if (!enabled) return

        preferences.ensureControlToken()
        val database = PerchApp.instance.database
        val backend = ServiceControlBackend(
            cameraUnavailable = startup::unavailable,
            recordingGap = startup::recordingGap,
            context = this,
            cameraEngine = cameraEngine,
            preferences = preferences,
            recordingDao = database.recordingDao(),
            alertDao = database.alertDao(),
            siren = siren,
            battery = batteryMonitor.status,
            whep = whep,
            awayServers = { code -> (if (code.isEmpty()) awayHost else familyHosts[code])?.iceServers.orEmpty() },
            greeter = greeter,
            messageStore = messages,
            scope = serviceScope
        )
        val api = ControlApi(backend,
            guests = { FamilyCode.decode(preferences.settingsFlow.value.familyCodes) },
            audit = AccessHistory(this)::record
        ) { preferences.settingsFlow.value.controlToken }
        controlServer = ControlServer(api, port, pages = AssetPages(assets)).also {
            if (!it.start()) Log.e(tag, "Control API could not bind")
        }
    }

    private fun startRetentionLoop() {
        serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    retention.enforce()
                    val cutoff = System.currentTimeMillis() - ALERT_KEEP_MS
                    PerchApp.instance.database.alertDao().pruneOldAlerts(cutoff)
                    alertManager.pruneSnapshots(cutoff)
                    Greeter.directory(this@RecordingService).listFiles()
                        ?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
                } catch (e: Exception) {
                    Log.e(tag, "Retention pass failed")
                }
                delay(RETENTION_INTERVAL_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val action = intent?.action ?: ACTION_START_MONITORING

        // A START that reaches an instance which already shut down (the Activity was still bound
        // when Stop was pressed) cannot be served: the camera and scopes are gone. Let it die;
        // the next bind creates a fresh service.
        if (shutdown.started) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (action) {
            ACTION_START_MONITORING -> {
                if (!foregroundStarted) {
                    // A sticky restart after the process was killed happens in the background,
                    // where Android may refuse a camera foreground service. Ask the user to tap
                    // instead of crashing (and being restarted, and crashing again).
                    try {
                        startForegroundServiceWithNotification()
                    } catch (e: Exception) {
                        Log.e(tag, "Could not enter the foreground; asking the user to resume")
                        ResumeNotifier.notify(this, ResumeNotifier.Reason.RESTART_BLOCKED)
                        if (preferences.settingsFlow.value.autoStartOnBoot) HandsFree.openPerch(this, HandsFree.AFTER_SERVICE_MS)
                        shutdown.run(ShutdownReason.FOREGROUND_DENIED)
                        return START_NOT_STICKY
                    }
                    ResumeNotifier.cancel(this)
                    // Android restarted Perch in the background, where it may start without a picture.
                    if (intent == null && preferences.settingsFlow.value.autoStartOnBoot) {
                        reclaimCamera = HandsFree.openPerch(this)
                        if (reclaimCamera) serviceScope.launch {
                            delay(RECLAIM_LIMIT_MS)
                            // Android kept Perch from opening, so only a tap brings the picture back.
                            if (reclaimCamera) ResumeNotifier.notify(this@RecordingService, ResumeNotifier.Reason.RESTART_BLOCKED)
                        }
                    }
                    val now = System.currentTimeMillis()
                    heartbeat.onServiceStarted(now)?.let { alertManager.onCameraWasOffline(it, now) }
                }
                if (reclaimCamera && intent != null) {
                    // Perch is on screen now, so Android gives this service the camera and the microphone.
                    reclaimCamera = false
                    ResumeNotifier.cancel(this)
                    runCatching { startForegroundCompat() }.onFailure { Log.w(tag, "Could not claim the camera again") }
                    cameraEngine.restart()
                }
                wakeLockManager.acquireWakeLock()
                startTimer()
            }
            ACTION_STOP_MONITORING -> shutdown.run(ShutdownReason.OWNER_STOP)
            ACTION_STOP_SIREN -> siren.stop()
        }

        return START_STICKY
    }

    private fun startForegroundServiceWithNotification() {
        serviceStartTime = System.currentTimeMillis()
        startForegroundCompat()
        foregroundStarted = true
        // Collect the initial value once, only after Android accepts the foreground service.
        serviceScope.launch { cameraEngine.observeRecording() }
        serviceScope.launch { startup.observe { updateNotification() } }
    }

    /**
     * Android only lets a service claim the microphone while the app is on screen, so it is claimed
     * at the start, whenever the phone allows it. Nothing listens until sound is recorded, a viewer
     * listens, or a visitor leaves a message.
     */
    private fun startForegroundCompat() {
        val content = ongoingContent()
        val notification = buildOngoingNotification(content)
        fun start(types: Int) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
            lastContent = content
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            start(0)
            return
        }
        val camera = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (PermissionHelper.hasAudioPermission(this)) {
            try {
                val both = camera or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                start(both)
                return
            } catch (e: SecurityException) {
                Log.w(tag, "The microphone cannot be used from here; going on without it")
            }
        }
        start(camera)
    }

    /** The user just allowed the microphone, with the app on screen. */
    fun onMicrophoneAllowed() {
        if (foregroundStarted && !shutdown.started) startForegroundCompat()
    }

    /** Refreshes the status notification; once a minute is plenty for a phone that never sleeps. */
    private fun startTimer() {
        if (timerJob?.isActive == true) return
        timerJob = serviceScope.launch {
            while (isActive) {
                heartbeat.beat()
                delay(NOTIFICATION_REFRESH_MS)
                updateNotification()
            }
        }
    }

    private data class OngoingContent(
        val uptime: String, val details: String, val sirenActive: Boolean, val monitoring: Boolean
    )
    private var lastContent: OngoingContent? = null
        set(value) {
            field = value
            if (value?.monitoring == true) startup.onMonitoringPosted()
        }

    private fun ongoingContent(): OngoingContent {
        val elapsedMin = (System.currentTimeMillis() - serviceStartTime) / 60_000
        val uptime = String.format(java.util.Locale.US, "%d:%02d", elapsedMin / 60, elapsedMin % 60)

        val engine = cameraEngine.engineState.value
        val status = cameraStatus.value.forDisplay(preferences.settingsFlow.value, engine)
        val recording = status == CameraStatus.BOUND && engine.isRecording
        val details = buildList {
            add(if (recording) "Recording" else status.label)
            if (recording && engine.isRecordingAudio) add("with sound")
            when (engine.streamState) {
                StreamState.LIVE -> add("streaming live")
                StreamState.CONNECTING, StreamState.RECONNECTING -> add("connecting stream")
                StreamState.IDLE -> Unit
            }
            if (whep.callCount.value > 0) add("a viewer is listening or talking")
            if (engine.isThermalThrottled) add("reduced quality (phone is hot)")
        }.joinToString(" · ")

        return OngoingContent(uptime, details, siren.active.value, monitoring = status == CameraStatus.BOUND && !recording)
    }

    private fun buildOngoingNotification(content: OngoingContent): Notification {
        val (uptime, details, sirenActive) = content
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, RecordingService::class.java).apply {
            action = ACTION_STOP_MONITORING
        }
        val pendingStop = PendingIntent.getService(this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE)

        val builder = NotificationCompat.Builder(this, PerchApp.CHANNEL_RECORDING_ID)
            .setSmallIcon(R.drawable.ic_notification).setColor(PerchApp.COLOR)
            .setContentTitle("Perch is on · $uptime")
            .setContentText(details)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingOpen)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", pendingStop)

        if (sirenActive) {
            val silence = PendingIntent.getService(
                this, 2,
                Intent(this, RecordingService::class.java).apply { action = ACTION_STOP_SIREN },
                PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_lock_silent_mode, "Silence siren", silence)
        }
        return builder.build()
    }

    private fun updateNotification() {
        if (!foregroundStarted || shutdown.started) return
        optionalNotification {
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val content = ongoingContent()
            if (content != lastContent) {
                notificationManager.notify(NOTIFICATION_ID, buildOngoingNotification(content))
                lastContent = content
            }
        }
    }

    private val shutdown = RecordingShutdown(
        markCleanStop = { heartbeat.markCleanStop() },
        cancelTimer = { timerJob?.cancel() },
        stopAway = {
            val host = awayHost
            awayHost = null
            host?.stop()
        },
        clearFamily = { familyHosts.clear() },
        stopControl = {
            val server = controlServer
            controlServer = null
            server?.stop()
        },
        stopSiren = { siren.shutdown() },
        releaseSpeaker = { speaker.release() },
        releaseCamera = { cameraEngine.release() },
        releaseAlerts = { alertManager.release() },
        releasePublisher = { publisher.release() },
        scheduleWhepRelease = {
            launchWhepRelease(warn = { Log.w(tag, "Could not release WHEP") }) { whep.release() }
        },
        releaseWakeLock = { wakeLockManager.releaseWakeLock() },
        stopBattery = { batteryMonitor.stop() },
        stopLifecycle = { serviceLifecycleOwner.stop() },
        cancelScope = { serviceScope.cancel() },
        resetVolume = { volume.reset() },
        notifyListener = {
            val listener = onShutdownListener
            onShutdownListener = null
            listener?.invoke()
        },
        removeForeground = { stopForeground(STOP_FOREGROUND_REMOVE) },
        stopSelf = { stopSelf() },
        warn = { step -> Log.w(tag, "Service shutdown failed at $step") }
    )

    override fun onDestroy() {
        super.onDestroy()
        shutdown.run(ShutdownReason.DESTROY)
    }

    companion object {
        const val NOTIFICATION_ID = 2001
        const val ACTION_START_MONITORING = "com.perch.cam.action.START_MONITORING"
        const val ACTION_STOP_MONITORING = "com.perch.cam.action.STOP_MONITORING"
        const val ACTION_STOP_SIREN = "com.perch.cam.action.STOP_SIREN"

        private const val RECLAIM_LIMIT_MS = 15_000L
        private const val NOTIFICATION_REFRESH_MS = 60_000L
        private const val RETENTION_INTERVAL_MS = 10 * 60_000L
        private const val ALERT_KEEP_MS = 30L * 24 * 60 * 60 * 1000
        private const val HOT_STREAM_FPS = 10

        fun startService(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_START_MONITORING
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_STOP_MONITORING
            }
            context.startService(intent)
        }
    }
}

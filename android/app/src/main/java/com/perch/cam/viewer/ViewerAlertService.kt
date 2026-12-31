package com.perch.cam.viewer

import android.app.Notification
import com.perch.cam.away.ViewerTunnels
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.filter
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.perch.cam.MainActivity
import com.perch.cam.NotificationSlot.VIEWER_STATUS
import com.perch.cam.PerchApp
import com.perch.cam.R
import com.perch.cam.viewer.ViewerAlertPrivacy.ALERT_ID
import com.perch.cam.viewer.ViewerAlertPrivacy.OFFLINE_ID
import com.perch.cam.receiver.ResumeNotifier
import com.perch.cam.data.PerchPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** The warning waits only for the stream that finished catch-up before its deadline. */
internal class AlertWarningGrace(private val graceMs: Long = 60_000L) {
    private val waiting = AtomicReference<CompletableDeferred<Unit>?>(null)

    fun afterCatchUp() {
        waiting.set(CompletableDeferred())
    }

    fun finishAttempt() {
        waiting.getAndSet(null)?.complete(Unit)
    }

    suspend fun awaitCurrentAttempt() {
        val attempt = waiting.get() ?: return
        withTimeoutOrNull(graceMs) { attempt.await() }
    }
}

/**
 * Tells this phone about people and motion at the paired cameras. It keeps one quiet connection
 * to each camera, over which the camera sends events, so there is no server in between and the
 * phone can sleep until something happens.
 */
class ViewerAlertService : Service() {

    private val tag = "Perch:ViewerAlerts"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val watchers = HashMap<String, Job>()
    private val connected = ConcurrentHashMap.newKeySet<String>()
    /** Cameras with an older Perch that cannot send alerts. */
    private val outdated = ConcurrentHashMap.newKeySet<String>()
    private val seen by lazy { getSharedPreferences("perch_alerts_seen", Context.MODE_PRIVATE) }
    private val viewerPrefs by lazy { ViewerAlertPrivacy.preferences(this) }
    private lateinit var preferences: PerchPreferences
    private lateinit var wakeLock: PowerManager.WakeLock
    @Volatile private var total = 0
    private val liveOnly = ConcurrentHashMap.newKeySet<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        preferences = PerchPreferences(this)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Perch::Alert").apply { setReferenceCounted(false) }
    }

    private var observing = false

    private fun observeCameras() {
        if (observing) return
        observing = true
        val store = CameraStore.get(this)
        scope.launch {
            combine(store.cameras, preferences.settingsFlow) { cameras, s -> (if (s.wantsViewerAlerts) cameras else emptyList()).map { Triple(it.id, it.token, it.service) } to s.remoteAlerts }
                .distinctUntilChanged()
                .collect { (keys, remote) ->
                    watchers.values.forEach { it.cancel() }
                    watchers.values.forEach { it.join() }
                    watchers.keys.forEach(::cancelOffline)
                    liveOnly.clear()
                    watchers.clear()
                    connected.clear()
                    outdated.clear()
                    watch(keys.map { it.first }, remote)
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        // A sticky restart can enter here without a request from the receiver or viewer.
        val plan = AlertStart.decide(preferences.settingsFlow.value) { CameraStore.get(this).snapshots.value }
        val started = plan.promote(
            foreground = { ServiceCompat.startForeground(this, VIEWER_STATUS.id, ongoing(), type) },
            warn = { ResumeNotifier.notify(this, ResumeNotifier.Reason.ALERTS_BLOCKED) },
            stop = { stopSelf() },
            clear = { ResumeNotifier.cancelViewer(this) }
        )
        if (!started) return START_NOT_STICKY
        observeCameras()
        return START_STICKY
    }

    private fun watch(ids: List<String>, remote: Boolean) {
        if (ids.isEmpty()) {
            stopSelf()
            return
        }
        total = ids.size
        watchers.keys.filterNot { it in ids }.forEach { watchers.remove(it)?.cancel(); connected.remove(it); outdated.remove(it) }
        val store = CameraStore.get(this)
        ids.forEach { id ->
            watchers.getOrPut(id) {
                scope.launch {
                    watchCamera(id, CameraClient(away = if (remote) ViewerTunnels.get(this@ViewerAlertService) else null) { store.cameras.value.first { it.id == id } }) {
                        store.cameras.value.firstOrNull { it.id == id }?.name ?: "Camera"
                    }
                }
            }
        }
        showState()
    }

    private suspend fun watchCamera(id: String, client: CameraClient, name: () -> String): Unit = coroutineScope {
        var warning: Job? = null
        val grace = AlertWarningGrace()
        val tunnels = ViewerTunnels.get(this@ViewerAlertService)
        val networks = tunnels.networks
        val cameraBack = tunnels.cameraBack.filter { it == id }.map { Unit }
        val delivery = AlertDelivery(
            read = { seen.getLong(id, -1L) },
            save = { remember(id, it) },
            choice = { preferences.settingsFlow.value.viewerAlerts },
            notify = { event, more, whenMs -> show(client, name(), event, more, whenMs) }
        )
        fun markConnected() {
            outdated.remove(id)
            if (connected.add(id)) showState()
        }
        suspend fun clearWarning() {
            val pending = warning
            warning = null // A network change can cancel the join below.
            ViewerNotifications.clearWarning(pending, grace) { cancelOffline(id) }
        }
        var failures = 0
        while (true) {
            val expected = client.prepareAlertRoute(networks)
            var outdatedNow = false
            try {
                networks.watch(expected) {
                    client.watchEvents(
                        onOpen = { cameraNow ->
                            delivery.catchUp(cameraNow, client::events)
                            // A quiet camera waits 50 seconds before its first heartbeat.
                            // Only the initial connection can show as connected on headers.
                            currentCoroutineContext().ensureActive()
                            grace.afterCatchUp()
                            if (warning == null && failures == 0) markConnected()
                        },
                        onHealthy = {
                            clearWarning()
                            failures = 0
                            markConnected()
                        },
                        onEvent = { event ->
                            // The phone may fall asleep again right after the message arrived.
                            wakeLock.acquire(WAKE_MS)
                            delivery.live(event)
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is CameraHttpException && e.status == 403) {
                    clearWarning()
                    connected.remove(id)
                    liveOnly.add(id)
                    showState()
                    return@coroutineScope
                }
                outdatedNow = e is CameraHttpException && e.status == 404
                Log.d(tag, "Lost camera alert connection")
            } finally {
                grace.finishAttempt()
            }
            connected.remove(id)
            if (outdatedNow) outdated.add(id) else outdated.remove(id)
            showState()
            if (warning == null) warning = launch {
                delay(120_000)
                val coroutine = currentCoroutineContext()
                ViewerNotifications.offline(grace) {
                    ViewerAlertPrivacy.post(viewerPrefs) { locked ->
                        coroutine.ensureActive()
                        if (CameraStore.get(this@ViewerAlertService).cameras.value.none { it.id == id }) return@post
                        getSystemService(NotificationManager::class.java).notify(id, OFFLINE_ID,
                            ViewerAlertPrivacy.offlineNotification(this@ViewerAlertService, id, name(), locked))
                    }
                }
            }
            if (networks.generation != expected) continue
            failures++
            val wait = if (outdatedNow) LONGEST_WAIT_MS else minOf(5_000L shl (failures - 1).coerceIn(0, 6), LONGEST_WAIT_MS)
            // Compare with the attempt, even if the network changed before we started waiting.
            withTimeoutOrNull(wait) {
                merge(networks.changes.filter { it != expected }.map { Unit }, cameraBack).first()
            }
        }
    }

    private fun remember(id: String, eventId: Long) = seen.edit().putLong(id, eventId).apply()

    private suspend fun show(client: CameraClient, camera: String, event: CameraEvent, more: Int, whenMs: Long) {
        val picture = ViewerAlertPrivacy.fetchPicture(viewerPrefs, event.hasSnapshot) {
            withTimeoutOrNull(8_000) {
                try {
                    client.snapshotBitmap(event.id, maxEdge = 960)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        }
        val coroutine = currentCoroutineContext()
        ViewerAlertPrivacy.post(viewerPrefs) { locked ->
            coroutine.ensureActive()
            if (CameraStore.get(this).cameras.value.none { it.id == event.cameraId }) return@post
            val notification = ViewerAlertPrivacy.eventNotification(this, camera, event, more, whenMs, picture, locked)
            getSystemService(NotificationManager::class.java).notify(event.cameraId, ALERT_ID, notification)
        }
    }

    private fun cancelOffline(id: String?) = ViewerNotifications.optional {
        getSystemService(NotificationManager::class.java).cancel(id, OFFLINE_ID)
    }

    private fun showState() = ViewerNotifications.optional {
        VIEWER_STATUS.post(this, ongoing())
    }

    private fun ongoing(): Notification {
        val here = connected.size
        val watching = (total - liveOnly.size).coerceAtLeast(0)
        val text = when {
            total == 0 -> "Connecting to your cameras"
            watching == 0 -> "Live-only codes have no alerts"
            here == watching -> if (watching == 1) "Connected to your camera" else "Connected to all $watching cameras"
            outdated.isNotEmpty() -> "Update Perch on your camera phone to get its alerts"
            here == 0 -> if (watching == 1) "Your camera is not reachable now" else "Your cameras are not reachable now"
            else -> "Connected to $here of $watching cameras"
        }
        val tap = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, PerchApp.CHANNEL_WATCHING_ID)
            .setSmallIcon(R.drawable.ic_notification).setColor(PerchApp.COLOR)
            .setContentTitle("Perch alerts are on")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(tap)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        ViewerNotifications.shutdown(
            clearOffline = {
                if (observing) {
                    getSystemService(NotificationManager::class.java).activeNotifications
                        .filter { it.id == OFFLINE_ID }.forEach { cancelOffline(it.tag) }
                }
            },
            release = { if (wakeLock.isHeld) wakeLock.release() },
            cancelStatus = { VIEWER_STATUS.cancel(this) }
        )
    }

    companion object {
        private const val WAKE_MS = 15_000L
        private const val LONGEST_WAIT_MS = 5 * 60_000L

        /** Starts it when this phone is a viewer with cameras. It stops by itself. */
        fun startIfWanted(context: Context) {
            val s = PerchPreferences(context).settingsFlow.value
            val plan = AlertStart.decide(s) { CameraStore.get(context).snapshots.value }
            plan.request(
                start = { context.startForegroundService(Intent(context, ViewerAlertService::class.java)) != null },
                warn = { ResumeNotifier.notify(context, ResumeNotifier.Reason.ALERTS_BLOCKED) },
                clear = { ResumeNotifier.cancelViewer(context) }
            )
        }
    }
}

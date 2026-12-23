package com.perch.cam.viewer

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.perch.cam.MainActivity
import com.perch.cam.PerchApp
import com.perch.cam.R
import com.perch.cam.receiver.ResumeNotifier
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PhoneRole
import com.perch.cam.data.ViewerAlerts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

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
    private val networkBack = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val seen by lazy { getSharedPreferences("perch_alerts_seen", Context.MODE_PRIVATE) }
    private lateinit var preferences: PerchPreferences
    private lateinit var wakeLock: PowerManager.WakeLock
    private var total = 0

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { networkBack.tryEmit(Unit) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        preferences = PerchPreferences(this)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Perch::Alert").apply { setReferenceCounted(false) }
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback) }

        val store = CameraStore.get(this)
        scope.launch {
            combine(store.cameras, preferences.settingsFlow) { cameras, s -> if (isWanted(s.role, s.viewerAlerts)) cameras else emptyList() }
                .map { list -> list.map { it.id } }
                .distinctUntilChanged()
                .collect(::watch)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, ongoing(), type)
        } catch (e: Exception) {
            Log.w(tag, "Could not stay connected in the background", e)
            ResumeNotifier.notify(this, ResumeNotifier.Reason.ALERTS_BLOCKED)
            stopSelf()
            return START_NOT_STICKY
        }
        ResumeNotifier.cancel(this)
        return START_STICKY
    }

    private fun watch(ids: List<String>) {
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
                    watchCamera(id, CameraClient { store.cameras.value.first { it.id == id } }) {
                        store.cameras.value.firstOrNull { it.id == id }?.name ?: "Camera"
                    }
                }
            }
        }
        showState()
    }

    private suspend fun watchCamera(id: String, client: CameraClient, name: () -> String) {
        var failures = 0
        while (true) {
            var outdatedNow = false
            try {
                client.watchEvents(
                    onOpen = {
                        failures = 0
                        connected.add(id)
                        outdated.remove(id)
                        showState()
                        catchUp(id, client, name)
                    },
                    onEvent = { event ->
                        // The phone may fall asleep again right after the message arrived.
                        wakeLock.acquire(WAKE_MS)
                        if (event.id > seen.getLong(id, 0L)) {
                            remember(id, event.id)
                            if (AlertFilter.wants(event, preferences.settingsFlow.value.viewerAlerts)) show(client, name(), event, 0)
                        }
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                outdatedNow = e is CameraHttpException && e.status == 404
                Log.d(tag, "Lost ${id.take(8)}: ${e.message}")
            }
            connected.remove(id)
            if (outdatedNow) outdated.add(id) else outdated.remove(id)
            showState()
            failures++
            val wait = if (outdatedNow) LONGEST_WAIT_MS else minOf(5_000L shl (failures - 1).coerceIn(0, 6), LONGEST_WAIT_MS)
            // A phone that comes home gets its Wi-Fi back: do not wait for the timer then.
            withTimeoutOrNull(wait) { networkBack.first() }
        }
    }

    private suspend fun catchUp(id: String, client: CameraClient, name: () -> String) {
        val now = System.currentTimeMillis()
        val events = client.events(now - AlertFilter.STILL_NEWS_MS, now + 60_000)
        val newest = events.maxOfOrNull { it.id } ?: return
        val last = seen.getLong(id, -1L)
        // A camera that was erased starts counting from 1 again.
        if (last >= 0 && last <= newest) {
            val missed = AlertFilter.missed(events, last, preferences.settingsFlow.value.viewerAlerts, now)
            missed.lastOrNull()?.let { show(client, name(), it, missed.size - 1) }
        }
        remember(id, newest)
    }

    private fun remember(id: String, eventId: Long) = seen.edit().putLong(id, eventId).apply()

    private suspend fun show(client: CameraClient, camera: String, event: CameraEvent, more: Int) {
        val picture = if (!event.hasSnapshot) null else withTimeoutOrNull(8_000) {
            runCatching { client.snapshot(event.id) }.getOrNull()?.let(::decode)
        }
        val open = Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_CAMERA_ID, event.cameraId)
            .putExtra(MainActivity.EXTRA_SHOW_DAY, event.kind == EventKind.MESSAGE)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val tap = PendingIntent.getActivity(
            this, event.cameraId.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (more > 0) "$camera, and $more more" else camera
        val builder = NotificationCompat.Builder(this, PerchApp.CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_notification).setColor(PerchApp.COLOR)
            .setContentTitle(event.title)
            .setContentText(text)
            .setWhen(event.timestamp)
            .setShowWhen(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            // The picture shows somebody's home, so a locked phone shows only that there is news.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(tap)
        if (picture != null) {
            builder.setLargeIcon(picture)
                .setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as Bitmap?))
        }
        // One notification per camera: the newest replaces the one before.
        getSystemService(NotificationManager::class.java).notify(event.cameraId, ALERT_ID, builder.build())
    }

    private fun decode(jpeg: ByteArray): Bitmap? =
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 2 })

    private fun showState() = getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, ongoing())

    private fun ongoing(): Notification {
        val here = connected.size
        val text = when {
            total == 0 -> "Connecting to your cameras"
            here == total -> if (total == 1) "Connected to your camera" else "Connected to all $total cameras"
            outdated.isNotEmpty() -> "Update Perch on your camera phone to get its alerts"
            here == 0 -> if (total == 1) "Your camera is not reachable now" else "Your cameras are not reachable now"
            else -> "Connected to $here of $total cameras"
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
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    companion object {
        private const val NOTIFICATION_ID = 3001
        private const val ALERT_ID = 3002
        private const val WAKE_MS = 15_000L
        private const val LONGEST_WAIT_MS = 5 * 60_000L

        private fun isWanted(role: PhoneRole, alerts: ViewerAlerts) = role == PhoneRole.VIEWER && alerts != ViewerAlerts.OFF

        /** Starts it when this phone is a viewer with cameras. It stops by itself. */
        fun startIfWanted(context: Context) {
            val s = PerchPreferences(context).settingsFlow.value
            if (!isWanted(s.role, s.viewerAlerts) || CameraStore.get(context).cameras.value.isEmpty()) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, ViewerAlertService::class.java))
            } catch (e: Exception) {
                Log.w("Perch:ViewerAlerts", "Android did not allow the start", e)
            }
        }
    }
}

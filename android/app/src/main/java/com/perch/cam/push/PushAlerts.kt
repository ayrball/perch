package com.perch.cam.push

import android.app.NotificationManager
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.perch.cam.BuildConfig
import com.perch.cam.away.AccountConfig
import com.perch.cam.away.CloudSession
import com.perch.cam.away.pushAccessToken
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PhoneRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.TimeUnit

object PushAlerts {
    internal const val NOTIFICATION = 3010
    internal const val ROLE = "role"
    private const val QUEUED = "wake_started"
    private const val DEVICE = "device"
    private const val ROTATE = "rotate"
    private val lock = Mutex()
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(8, TimeUnit.SECONDS).build()
    }

    internal val configured: Boolean
        get() = AccountConfig.configured != null && listOf(
            BuildConfig.FCM_APP_ID, BuildConfig.FCM_PROJECT_ID, BuildConfig.FCM_SENDER_ID, BuildConfig.FCM_API_KEY
        ).all { it.isNotBlank() }

    internal fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("perch_optional_push", Context.MODE_PRIVATE)

    private fun settings(context: Context) = PerchPreferences(context).settingsFlow.value

    internal fun viewer(context: Context): Boolean {
        if (!configured || prefs(context).getString(ROLE, null) != PhoneRole.VIEWER.name) return false
        val s = settings(context)
        return PushPolicy.receives(s.role, prefs(context).getString(ROLE, null), s.viewerAlerts) &&
            runCatching { CloudSession.get(context)?.login?.value != null }.getOrDefault(false)
    }

    /** A data message can start a new process before any activity or renewal worker runs. */
    internal fun initializeReceiver(context: Context) {
        if (viewer(context)) runCatching { messaging(context) }
    }

    @Synchronized
    private fun messaging(context: Context): FirebaseMessaging {
        check(configured)
        val options = FirebaseOptions.Builder()
            .setApplicationId(BuildConfig.FCM_APP_ID)
            .setProjectId(BuildConfig.FCM_PROJECT_ID)
            .setGcmSenderId(BuildConfig.FCM_SENDER_ID)
            .setApiKey(BuildConfig.FCM_API_KEY)
            .build()
        val app = FirebaseApp.getApps(context).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
            ?: FirebaseApp.initializeApp(context.applicationContext, options)
        check(app.options == options)
        return FirebaseMessaging.getInstance()
    }

    private fun post(access: String, action: PushAction, device: UUID? = null, token: String? = null,
                     event: WakeEvent? = null): Boolean {
        val config = AccountConfig.configured ?: return false
        if (access.isBlank() || access.length > 8192 || access.any { it !in '!'..'~' }) return false
        val request = Request.Builder().url(config.service + action.path)
            .header("Authorization", "Bearer $access")
            .post(action.body(device, token, event).toRequestBody("application/json".toMediaType()))
            .build()
        return http.newCall(request).execute().use { it.isSuccessful }
    }

    private suspend fun attempt(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** Explicit settings action. Cameras send only and never acquire a messaging token. */
    internal suspend fun enable(context: Context, role: PhoneRole): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            attempt {
                if (!configured || role == PhoneRole.UNSET || role != settings(context).role) return@attempt false
                val session = CloudSession.get(context) ?: return@attempt false
                val login = session.login.value ?: return@attempt false
                if (session.busy.value) return@attempt false
                val access = pushAccessToken(context) ?: return@attempt false
                val store = prefs(context)
                if (store.contains(ROLE) || session.login.value !== login || session.busy.value) return@attempt false
                if (role == PhoneRole.VIEWER) {
                    if (!PushPolicy.receives(role, role.name, settings(context).viewerAlerts)) return@attempt false
                    val device = UUID.randomUUID()
                    val fcm = messaging(context)
                    // An interrupted registration or failed removal must not reuse another account's token.
                    if (store.getBoolean(ROTATE, false)) Tasks.await(fcm.deleteToken(), 10, TimeUnit.SECONDS)
                    check(store.edit().putBoolean(ROTATE, true).commit())
                    val token = Tasks.await(fcm.token, 15, TimeUnit.SECONDS)
                    if (session.login.value !== login || session.busy.value) return@attempt false
                    if (!post(access, PushAction.REGISTER, device, token)) return@attempt false
                    check(store.edit().putString(DEVICE, device.toString()).putString(ROLE, role.name).commit())
                    PushRefresh.schedule(context)
                } else {
                    check(store.edit().putString(DEVICE, UUID.randomUUID().toString()).putString(ROLE, role.name).commit())
                }
                true
            }
        }
    }

    internal suspend fun refresh(context: Context): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            attempt {
                if (!viewer(context)) return@attempt true
                val device = UUID.fromString(prefs(context).getString(DEVICE, null) ?: return@attempt false)
                val access = pushAccessToken(context) ?: return@attempt false
                val token = Tasks.await(messaging(context).token, 15, TimeUnit.SECONDS)
                viewer(context) && post(access, PushAction.REGISTER, device, token)
            }
        }
    }

    suspend fun wake(context: Context) {
        if (!configured || prefs(context).getString(ROLE, null) != PhoneRole.CAMERA.name) return
        withContext(Dispatchers.IO) {
            lock.withLock {
                val store = prefs(context)
                val id = store.getString(DEVICE, null) ?: return@withLock
                val now = System.currentTimeMillis()
                if (PushPolicy.recent(now, store.getLong("sent", 0))) return@withLock
                if (PushPolicy.pending(now, store.getLong(QUEUED, 0), 0, id, id)) return@withLock
                val event = WakeEvent()
                if (!deliver(context, id, now, 0, event)) {
                    PushWakeRetry.schedule(context, id, now, event)
                    store.edit().putLong(QUEUED, now).apply()
                }
            }
        }
    }

    /** True means delivered or intentionally discarded. Never replay across consent changes. */
    private suspend fun deliver(context: Context, id: String, started: Long, attemptNumber: Int, event: WakeEvent): Boolean {
        val store = prefs(context)
        fun allowed(): Boolean {
            val s = settings(context)
            return configured && s.awayEnabled && PushPolicy.sends(s.role, store.getString(ROLE, null)) &&
                PushPolicy.pending(System.currentTimeMillis(), started, attemptNumber, store.getString(DEVICE, null), id)
        }
        if (!allowed()) return true
        return attempt {
            val session = CloudSession.get(context) ?: return@attempt true
            val login = session.login.value ?: return@attempt true
            val access = pushAccessToken(context) ?: return@attempt false
            if (!allowed() || session.login.value !== login || session.busy.value) return@attempt true
            if (!post(access, PushAction.WAKE, event = event)) return@attempt false
            store.edit().putLong("sent", System.currentTimeMillis()).apply()
            true
        }
    }

    internal suspend fun retryWake(context: Context, id: String, started: Long, number: Int, event: WakeEvent): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val store = prefs(context)
                if (store.getLong(QUEUED, 0) != started || store.getString(DEVICE, null) != id) return@withLock true
                val done = deliver(context, id, started, number, event) || number + 1 >= PushPolicy.RETRIES
                if (done) store.edit().remove(QUEUED).apply()
                done
            }
        }

    /** Call before clearing Auth0 credentials, outside the account's credential lock. */
    suspend fun unregister(context: Context) {
        disable(context)
    }

    internal suspend fun disable(context: Context): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        lock.withLock {
            val store = prefs(context)
            val device = if (store.getString(ROLE, null) == PhoneRole.VIEWER.name) store.getString(DEVICE, null) else null
            val rotate = store.getBoolean(ROTATE, false)
            val saved = store.edit().remove(ROLE).remove(QUEUED).remove(DEVICE).remove("received").remove("sent").commit()
            attempt { PushWakeRetry.cancel(context); true }
            if (!rotate && device == null) return@withLock saved
            attempt {
                PushRefresh.cancel(context)
                context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
                true
            }
            val removed = device == null || attempt {
                val access = pushAccessToken(context) ?: return@attempt false
                post(access, PushAction.REMOVE, UUID.fromString(device))
            }
            val deleted = !rotate || attempt {
                Tasks.await(messaging(context).deleteToken(), 10, TimeUnit.SECONDS)
                store.edit().remove(ROTATE).commit()
            }
            saved && removed && deleted
        }
    }
}

package com.perch.cam.away

import android.content.Context
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.auth0.android.Auth0
import com.auth0.android.authentication.AuthenticationAPIClient
import com.auth0.android.authentication.storage.SecureCredentialsManager
import com.auth0.android.authentication.storage.SharedPreferencesStorage
import com.auth0.android.provider.WebAuthProvider
import com.perch.cam.push.PushAlerts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** Shared by both phone roles, including a camera started without an activity. */
internal class CloudSession private constructor(context: Context, val config: AccountConfig) {
    private val auth = Auth0.getInstance(context, config.clientId, config.domain)
    private val credentials = SecureCredentialsManager(
        AuthenticationAPIClient(auth), context, SharedPreferencesStorage(context, "perch_auth0")
    )
    private val tickets = AccountTickets(config)
    private val lock = Mutex()
    val busy = MutableStateFlow(false)
    val notice = MutableStateFlow<String?>(null)
    // A new identity on every login lets sockets distinguish a quick sign-out and sign-in.
    val login = MutableStateFlow<Any?>(null)

    init {
        // Never reuse credentials after installing a build for a different service or tenant.
        val binding = context.getSharedPreferences("perch_account_binding", Context.MODE_PRIVATE)
        val current = listOf(config.service, config.domain, config.clientId, config.audience).joinToString("\n")
        if (binding.getString("configuration", null) != current) {
            credentials.clearCredentials()
            binding.edit().putString("configuration", current).apply()
        }
        if (credentials.hasValidCredentials()) login.value = Any()
    }

    fun signIn(activity: ComponentActivity) = interact(activity) {
        // Universal Login uses the SDK's authorization code flow with PKCE.
        val result = WebAuthProvider.login(auth)
            .withScheme("https")
            .withAudience(config.audience)
            .withScope("openid offline_access perch:connect")
            .withParameters(mapOf("prompt" to "login"))
            .await(activity)
        if (result.scope?.split(' ')?.contains("perch:connect") == false) {
            notice.value = "This account does not have permission to connect."
            return@interact
        }
        withContext(Dispatchers.IO) {
            lock.withLock {
                credentials.saveCredentials(result)
                login.value = Any()
            }
        }
    }

    fun signOut(activity: ComponentActivity) = interact(activity) {
        withContext(Dispatchers.IO + NonCancellable) {
            // Push removal needs the current token and takes its own lock.
            try {
                PushAlerts.unregister(activity.applicationContext)
            } finally {
                login.value = null
                lock.withLock { credentials.clearCredentials() }
            }
        }
        WebAuthProvider.logout(auth).withScheme("https").await(activity)
    }

    // The browser can stop the activity and remove the settings composable while login is pending.
    private fun interact(activity: ComponentActivity, action: suspend () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        notice.value = null
        activity.lifecycleScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice.value = "Account request did not finish. Check your connection and try again."
            } finally {
                busy.value = false
            }
        }
    }

    /** Serialize refresh and sign-out. SDK refresh can write rotated credentials after caller cancellation. */
    suspend fun token(session: Any, rejected: String? = null): String = withContext(Dispatchers.IO) {
        lock.withLock {
            check(login.value === session)
            val token = withContext(NonCancellable) {
                val saved = credentials.awaitCredentials(null, 45)
                if (saved.accessToken == rejected) {
                    credentials.awaitCredentials(null, 45, emptyMap(), true).accessToken
                } else saved.accessToken
            }
            check(login.value === session && token.isNotBlank())
            token
        }
    }

    suspend fun ticket(session: Any, service: String, room: String, role: String, shared: Boolean): String {
        require(config.matches(service))
        if (role == "viewer" && !pace.mayTry(room)) throw IOException("Waiting before the next try")
        var rejected: String? = null
        while (true) {
            val access = try {
                token(session, rejected)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (login.value === session) notice.value = "Could not refresh sign-in. Check the network or sign in again."
                throw IOException("Perch sign-in unavailable")
            }
            try {
                return tickets.issue(service, room, role, access, shared).also {
                    notice.value = null
                    if (role == "viewer") pace.used(room)
                }
            } catch (e: TicketFailure) {
                if (e.status == 401 && rejected == null) {
                    rejected = access
                    continue
                }
                notice.value = when (e.status) {
                    401, 403 -> "Check account permissions and sign in again."
                    429 -> "The service has reached its connection limit. Try later."
                    else -> "The service could not issue a connection ticket."
                }
                throw IOException("Perch ticket unavailable")
            }
        }
    }

    companion object {
        private var instance: CloudSession? = null
        val pace = TicketPace(SystemClock::elapsedRealtime)

        @Synchronized
        fun get(context: Context): CloudSession? {
            val config = AccountConfig.configured ?: return null
            return instance ?: CloudSession(context.applicationContext, config).also { instance = it }
        }
    }
}

/** For push registration at the configured HTTPS Perch service only. Never starts browser login. */
internal suspend fun pushAccessToken(context: Context): String? {
    return try {
        val account = CloudSession.get(context) ?: return null
        val session = account.login.value ?: return null
        account.token(session)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

package com.perch.cam.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** One owner across screens. Each picker, consent and verification gets a fresh, single-use ID. */
internal class DriveAttempts<I : Any> {
    private val current = MutableStateFlow<String?>(null)
    val active = current.asStateFlow()
    private var external = false
    private var launch: (() -> I)? = null
    private var account: String? = null
    private var verifying = false
    private var afterConsent = false

    fun beginPicker(create: () -> I) = start(null, create)

    fun begin(name: String?, intent: I? = null): String {
        require(intent != null || !name.isNullOrBlank())
        return start(name, intent?.let { value -> { value } })
    }

    @Synchronized
    private fun start(name: String?, create: (() -> I)?, approvedConsent: Boolean = false): String {
        afterConsent = approvedConsent
        account = name
        launch = create
        external = create != null
        verifying = false
        return UUID.randomUUID().toString().also { current.value = it }
    }

    // A restored launcher waits for its existing result. Only verification returns false.
    fun launchIfNeeded(id: String, open: (I) -> Unit, failed: (String) -> Unit): Boolean {
        val create = synchronized(this) {
            if (current.value != id) return true
            if (!external) return false
            val pending = launch ?: return true
            launch = null
            pending
        }
        try {
            val intent = create()
            if (current.value == id) open(intent)
        } catch (e: Exception) {
            synchronized(this) {
                if (current.value == id) {
                    clear()
                    if (e !is CancellationException) failed("Could not open Google Drive sign-in. Try again.")
                }
            }
            if (e is CancellationException) throw e
        }
        return true
    }

    // Only the picker may supply a name. Consent always uses the account we verified.
    @Synchronized
    fun result(id: String, approved: Boolean, picked: String?, denied: () -> Unit): String? {
        if (current.value != id || !external || launch != null) return null
        val name = account ?: picked
        if (!approved || name.isNullOrBlank()) {
            val consent = account != null
            clear()
            if (consent) denied()
            return null
        }
        return start(name, null, approvedConsent = account != null)
    }

    suspend fun <T> verifySignIn(
        id: String,
        check: suspend (String) -> DriveResult<T>,
        consentIntent: (DriveResult.AuthRequired) -> I?,
        consent: (String) -> Unit,
        error: (String) -> Unit,
        success: (String, T) -> Unit
    ) = verify(id, check) { name, result ->
        when (result) {
            is DriveResult.Success -> success(name, result.value)
            is DriveResult.AuthRequired -> {
                // verify cleared the busy ID. Only an explicit sign-in can start another consent cycle.
                val intent = consentIntent(result)
                when {
                    afterConsent -> error("Google Drive still needs permission. Try signing in again.")
                    intent == null -> error("Google rejected the sign-in. Check the OAuth setup in docs/GOOGLE_DRIVE_SETUP.md.")
                    else -> consent(begin(name, intent))
                }
            }
            is DriveResult.QuotaExceeded -> error("This Google account has no storage left.")
            is DriveResult.Failed -> error(result.message)
        }
    }

    suspend fun <T> verify(id: String, check: suspend (String) -> T, finish: (String, T) -> Unit) {
        val context = currentCoroutineContext()
        val name = synchronized(this) {
            if (current.value != id || external || verifying) return
            verifying = true
            requireNotNull(account)
        }
        try {
            context.ensureActive()
            val response = check(name)
            synchronized(this) {
                context.ensureActive()
                if (current.value != id) return
                // Keep every success write and any transition to consent under the disconnect lock.
                clear()
                finish(name, response)
            }
        } finally {
            synchronized(this) { if (current.value == id) clear() }
        }
    }

    @Synchronized
    fun disconnect(remove: () -> Unit) {
        clear()
        remove()
    }

    private fun clear() {
        launch = null
        account = null
        current.value = null
    }
}

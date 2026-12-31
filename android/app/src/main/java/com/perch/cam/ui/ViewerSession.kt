package com.perch.cam.ui

import android.app.Activity
import android.app.KeyguardManager
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.util.Rational
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.perch.cam.viewer.ViewerAlertPrivacy
import org.json.JSONArray

internal val LocalViewer = staticCompositionLocalOf<ViewerSession> { error("Missing viewer session") }

/** Only preferences survive process death. Each activity starts locked if protection is on. */
internal class ViewerSession(private val activity: ComponentActivity) {
    val window get() = activity.window
    private val prefs = ViewerAlertPrivacy.preferences(activity)
    var lockEnabled by mutableStateOf(ViewerAlertPrivacy.locked(prefs))
        private set
    var unlocked by mutableStateOf(false)
        private set
    var layout by mutableStateOf(WallLayout.entries.firstOrNull { it.name == prefs.getString("layout", null) } ?: WallLayout.AUTO)
        private set
    var order by mutableStateOf(runCatching {
        val array = JSONArray(prefs.getString("order", "[]") ?: "[]")
        List(array.length()) { array.getString(it) }
    }.getOrDefault(emptyList()))
        private set
    var fullscreen by mutableStateOf(prefs.getBoolean("fullscreen", true))
        private set
    val supportsPip = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    var allowPip by mutableStateOf(prefs.getBoolean("pip", true))
        private set
    var inPip by mutableStateOf(activity.isInPictureInPictureMode)
    var busy by mutableStateOf(false)
        private set
    private var signal: CancellationSignal? = null
    private var enrolling = false
    private val credential = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        finishPrompt(it.resultCode == Activity.RESULT_OK)
    }

    val downloads = ClipDownloads(activity, this)

    fun chooseLayout(value: WallLayout) {
        layout = value
        prefs.edit().putString("layout", value.name).apply()
    }

    fun reorder(ids: List<String>) {
        order = ids
        prefs.edit().putString("order", JSONArray(ids).toString()).apply()
    }

    fun useFullscreen(value: Boolean) {
        fullscreen = value
        prefs.edit().putBoolean("fullscreen", value).apply()
    }

    fun usePip(value: Boolean) {
        allowPip = value
        prefs.edit().putBoolean("pip", value).apply()
    }

    fun enterPip() {
        if (!supportsPip || !allowPip || inPip || (lockEnabled && !unlocked)) return
        val params = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
        if (!runCatching { activity.enterPictureInPictureMode(params) }.getOrDefault(false)) {
            notifyUser("Allow picture-in-picture for Perch in Android settings.")
        }
    }

    var manualClearRequired by mutableStateOf(ViewerAlertPrivacy.needsManualClear(prefs))
        private set

    fun confirmManualClear() {
        ViewerAlertPrivacy.confirmManualClear(prefs)
        manualClearRequired = ViewerAlertPrivacy.needsManualClear(prefs)
    }

    fun warnReplacementBlocked() {
        notifyUser("Perch kept the old pairing. Clear old alerts, including snoozed alerts, then try pairing again.")
    }

    fun warnRemovalBlocked() {
        notifyUser("Camera still paired. Clear old Perch alerts manually, then try removal again.")
    }

    fun warnIfCleanupPending() {
        if (ViewerAlertPrivacy.cleanupPending(prefs)) {
            notifyUser("Old Perch alerts may show details. Clear them manually, including snoozed alerts.")
        }
    }

    fun warnAboutCameraList() {
        notifyUser("Cannot read the full camera list. Perch blocks changes and retries when you return to the viewer.")
    }

    fun refreshLock() {
        manualClearRequired = ViewerAlertPrivacy.needsManualClear(prefs)
        // Another activity can enable protection while this one is stopped.
        lockEnabled = ViewerAlertPrivacy.locked(prefs)
    }

    fun lock() {
        unlocked = false
        downloads.onLock()
    }

    fun disableLock() {
        if (!unlocked) return
        updateLock(false)
    }

    private fun updateLock(enabled: Boolean) {
        val cleared = ViewerAlertPrivacy.setLock(prefs, enabled) { ViewerAlertPrivacy.clearAlerts(activity) }
        lockEnabled = enabled
        if (!cleared) notifyUser("Viewer lock is on. Clear old Perch alerts manually, including snoozed alerts.")
    }

    private fun notifyUser(message: CharSequence) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    private fun finishPrompt(ok: Boolean) {
        if (!busy) return
        busy = false
        signal = null
        if (ok) {
            unlocked = true
            if (enrolling) updateLock(true)
            downloads.startIfReady()
        }
        enrolling = false
    }

    fun dispose() {
        downloads.dispose()
        signal?.cancel()
        finishPrompt(false)
    }

    @Suppress("DEPRECATION")
    fun authenticate(enable: Boolean = false) {
        if (busy) return
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isDeviceSecure != true) {
            notifyUser("Set a screen lock in Android settings first.")
            return
        }
        busy = true
        enrolling = enable
        val title = if (enable) "Protect Perch viewer" else "Unlock Perch viewer"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val builder = BiometricPrompt.Builder(activity).setTitle(title)
                if (Build.VERSION.SDK_INT >= 30) {
                    builder.setAllowedAuthenticators(Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL)
                } else builder.setDeviceCredentialAllowed(true)
                val cancel = CancellationSignal()
                signal = cancel
                builder.build().authenticate(cancel, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = finishPrompt(true)
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        finishPrompt(false)
                        notifyUser(errString)
                    }
                })
            } else {
                credential.launch(checkNotNull(keyguard.createConfirmDeviceCredentialIntent(title, null)))
            }
        } catch (_: RuntimeException) {
            finishPrompt(false)
            notifyUser("Android could not open the unlock screen. Try again.")
        }
    }
}

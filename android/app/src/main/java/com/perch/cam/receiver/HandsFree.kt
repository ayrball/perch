package com.perch.cam.receiver

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.perch.cam.MainActivity
import com.perch.cam.util.PermissionHelper
import java.lang.ref.WeakReference

/**
 * Starts the camera again without a tap. Android gives the camera only to an app that is on screen,
 * so Perch opens itself. It may do that from the background once the owner has allowed "Display
 * over other apps".
 */
object HandsFree {
    /** Long enough for a service that gives up to be gone before the app starts a new one. */
    const val AFTER_SERVICE_MS = 1_500L

    /** Whatever happens, the lock screen is back in front after this time. */
    private const val LONGEST_OPENING_MS = 15_000L

    /** Only Perch itself can set this, so no other app can light up the screen or pass the lock screen. */
    @Volatile private var opening = false
    private val main = Handler(Looper.getMainLooper())
    private val giveUp = Runnable { opening = false }

    fun isAllowed(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun askPermission(context: Context) {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
        }
    }

    /** False when the owner has not allowed it, or Perch may not use the camera. */
    fun openPerch(context: Context, delayMs: Long = 0): Boolean {
        if (!isAllowed(context) || !PermissionHelper.hasCameraPermission(context)) return false
        val app = context.applicationContext
        val open = Runnable {
            opening = true
            // Android does not say when it blocks the start.
            main.removeCallbacks(giveUp)
            main.postDelayed(giveUp, LONGEST_OPENING_MS)
            try {
                app.startActivity(
                    Intent(app, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            } catch (e: Exception) {
                opening = false
                Log.w("Perch:HandsFree", "Perch could not open itself", e)
            }
        }
        // At once where possible: a boot broadcast that has ended does not keep Perch alive.
        if (delayMs == 0L) open.run() else main.postDelayed(open, delayMs)
        return true
    }

    /**
     * Lets the screen come on, in front of the lock screen, until the camera has started. True when
     * Perch opened itself, so nobody is there to answer a question.
     */
    fun onActivityOpened(activity: Activity, cameraRuns: Boolean): Boolean {
        if (!opening) return false
        opening = false
        if (cameraRuns) return true
        showOverLockScreen(activity, true)
        val opened = WeakReference(activity)
        main.postDelayed({ opened.get()?.let(::onCameraStarted) }, LONGEST_OPENING_MS)
        return true
    }

    fun onCameraStarted(activity: Activity) = showOverLockScreen(activity, false)

    private fun showOverLockScreen(activity: Activity, on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(on)
            activity.setTurnScreenOn(on)
        } else {
            @Suppress("DEPRECATION")
            val flags = android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (on) activity.window.addFlags(flags) else activity.window.clearFlags(flags)
        }
    }
}

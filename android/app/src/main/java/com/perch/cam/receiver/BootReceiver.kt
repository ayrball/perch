package com.perch.cam.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PhoneRole
import com.perch.cam.service.Heartbeat
import com.perch.cam.service.RecordingService
import com.perch.cam.util.PermissionHelper
import com.perch.cam.viewer.ViewerAlertService

class BootReceiver : BroadcastReceiver() {

    private val tag = "Perch:BootReceiver"

    override fun onReceive(context: Context, intent: Intent) {
        val settings = PerchPreferences(context).settingsFlow.value
        if (settings.role == PhoneRole.VIEWER && intent.action in BootPolicy.TRIGGER_ACTIONS) {
            ViewerAlertService.startIfWanted(context)
            return
        }
        val decision = BootPolicy.decide(
            action = intent.action,
            autoStartOnBoot = settings.autoStartOnBoot,
            isCamera = settings.role == PhoneRole.CAMERA,
            hasCameraPermission = PermissionHelper.hasCameraPermission(context),
            canOpenItself = HandsFree.isAllowed(context),
            stoppedByOwner = Heartbeat(context).wasStoppedByOwner,
            sdkInt = Build.VERSION.SDK_INT
        )
        Log.d(tag, "Broadcast ${intent.action}: $decision")
        val reason = if (intent.action == BootPolicy.ACTION_MY_PACKAGE_REPLACED) {
            ResumeNotifier.Reason.UPDATED
        } else {
            ResumeNotifier.Reason.BOOT
        }

        when (decision) {
            BootDecision.IGNORE -> Unit
            BootDecision.START_SERVICE -> try {
                RecordingService.startService(context)
            } catch (e: Exception) {
                Log.w(tag, "Direct service start failed; asking the user instead", e)
                ResumeNotifier.notify(context, reason)
            }
            BootDecision.OPEN_PERCH -> {
                // Goes away when the camera starts, and stays if Android stops Perch from opening.
                ResumeNotifier.notify(context, reason)
                HandsFree.openPerch(context)
            }
            BootDecision.ASK_TO_RESUME -> ResumeNotifier.notify(context, reason)
            BootDecision.ASK_FOR_PERMISSION -> ResumeNotifier.notify(context, ResumeNotifier.Reason.PERMISSION)
        }
    }
}

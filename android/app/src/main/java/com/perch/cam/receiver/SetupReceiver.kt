package com.perch.cam.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Base64
import com.perch.cam.control.RemoteSettings
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PhoneRole
import com.perch.cam.util.LocalNetwork
import com.perch.cam.util.PermissionHelper
import com.perch.cam.viewer.PairedCamera
import com.perch.cam.viewer.PairingCode
import com.perch.cam.viewer.PairingQr

/**
 * Lets a computer on the USB cable set this phone up as a camera (tools/setup-camera.ps1), for a
 * phone whose screen is broken. The manifest allows only callers that hold DUMP: the adb shell
 * does, and ordinary apps can't get it. Nothing here goes to the log, as the answer has the token.
 */
class SetupReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!isOrderedBroadcast) return
        val preferences = PerchPreferences(context)
        when (intent.action) {
            ACTION_SETUP -> {
                if (preferences.settingsFlow.value.role == PhoneRole.VIEWER && !intent.getBooleanExtra(EXTRA_SWITCH, false)) return answer("viewer")
                if (!PermissionHelper.hasCameraPermission(context)) return answer("no-camera-permission")
                val wasCamera = preferences.settingsFlow.value.role == PhoneRole.CAMERA
                val name = intent.getStringExtra(EXTRA_NAME_BASE64)
                    ?.let { runCatching { String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull() }
                    ?.let(RemoteSettings::cleanName)
                preferences.becomeCamera(name ?: Build.MODEL ?: "Camera")
                // An update leaves a camera that the owner paused as it is.
                if (name != null) preferences.updateSettings { it.copy(cameraName = name) }
                if (!wasCamera) preferences.updateSettings { it.copy(autoStartOnBoot = true, continuousRecording = true) }
                answer("ok")
            }
            ACTION_CODE -> {
                val s = preferences.settingsFlow.value
                val hosts = LocalNetwork.addresses()
                if (s.role != PhoneRole.CAMERA) return answer("not-a-camera")
                if (hosts.isEmpty()) return answer("no-network")
                val code = PairingCode.encode(PairedCamera(s.cameraId, s.cameraName, s.controlPort, s.controlToken, hosts.take(8)))
                answer("$code|${Base64.encodeToString(PairingQr.png(code), Base64.NO_WRAP)}")
            }
        }
    }

    private fun answer(data: String) {
        resultCode = 1
        resultData = data
    }

    private companion object {
        const val ACTION_SETUP = "com.perch.cam.action.SETUP_CAMERA"
        const val ACTION_CODE = "com.perch.cam.action.PAIRING_CODE"
        const val EXTRA_NAME_BASE64 = "name64"
        const val EXTRA_SWITCH = "switch"
    }
}

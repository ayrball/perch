package com.perch.cam

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import com.perch.cam.data.PerchPreferences
import com.perch.cam.data.PhoneRole
import com.perch.cam.receiver.HandsFree
import com.perch.cam.service.RecordingService
import com.perch.cam.ui.LocalViewer
import com.perch.cam.ui.OpenCamera
import com.perch.cam.ui.PerchUi
import com.perch.cam.ui.PhoneActions
import com.perch.cam.ui.ViewerSession
import com.perch.cam.util.PermissionHelper

class MainActivity : ComponentActivity() {

    private val viewer by lazy { ViewerSession(this) }
    private lateinit var preferences: PerchPreferences
    private val recordingService = mutableStateOf<RecordingService?>(null)
    private var isBound = false
    private var serviceRequested = false
    private var cameraRefused = false

    // Nobody looks at the screen then, and a question on top of Perch would cost it the camera.
    private var openedItself = false
    private val hasCamera = mutableStateOf(false)

    // True after the service stopped itself (e.g. the notification's Stop button).
    private val monitoringStopped = mutableStateOf(false)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as RecordingService.LocalBinder
            recordingService.value = binder.getService()
            isBound = true
            HandsFree.onCameraStarted(this@MainActivity)
            // A bound client keeps a stopped service alive, so let go when it shuts down.
            binder.setOnShutdown { releaseService(stopped = true) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            recordingService.value = null
            isBound = false
        }
    }

    // Set when a notification asks to open Settings (e.g. "Google Drive needs you to sign in").
    private val openSettingsRequest = mutableStateOf(false)

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        // Camera is essential; without the microphone Perch still records, just silently.
        hasCamera.value = PermissionHelper.hasCameraPermission(this)
        if (hasCamera.value) {
            startAndBindRecordingService()
        } else if (!shouldShowRequestPermissionRationale(android.Manifest.permission.CAMERA) && permissions.isNotEmpty()) {
            // Android no longer shows its question, so only the app's settings page can allow it.
            cameraRefused = true
        }
    }

    // Set when an alert is tapped: the camera, and whether to show its day instead of its picture.
    private val openCameraRequest = mutableStateOf<OpenCamera?>(null)

    private fun readRequest(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) openSettingsRequest.value = true
        intent.getStringExtra(EXTRA_CAMERA_ID)?.let { id ->
            openCameraRequest.value = OpenCamera(
                id, intent.getBooleanExtra(EXTRA_SHOW_DAY, false), intent.getLongExtra(EXTRA_EVENT_TIMESTAMP, 0L)
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openedItself = HandsFree.onActivityOpened(this, cameraRuns = isBound)
        setIntent(intent)
        readRequest(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        openCameraRequest.value?.takeIf { it.day }?.let {
            outState.putString(EXTRA_CAMERA_ID, it.id)
            outState.putLong(EXTRA_EVENT_TIMESTAMP, it.timestamp)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openedItself = HandsFree.onActivityOpened(this, cameraRuns = false)
        // Restore only a pending day request. Replaying the intent would undo manual selections.
        if (savedInstanceState == null) {
            intent?.let(::readRequest)
        } else {
            savedInstanceState.getString(EXTRA_CAMERA_ID)?.let { id ->
                openCameraRequest.value = OpenCamera(id, day = true, timestamp = savedInstanceState.getLong(EXTRA_EVENT_TIMESTAMP))
            }
        }

        preferences = PerchPreferences(this)
        hasCamera.value = PermissionHelper.hasCameraPermission(this)
        enableEdgeToEdge()

        val actions = PhoneActions(
            startCamera = ::startCamera,
            stopCamera = { if (serviceRequested) RecordingService.stopService(this) },
            allowCamera = {
                if (cameraRefused) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                } else startCamera()
            }
        )
        val session = viewer
        setContent {
            CompositionLocalProvider(LocalViewer provides session) {
                PerchUi(
                    prefs = preferences,
                    service = recordingService.value,
                    stopped = monitoringStopped.value,
                    hasCamera = hasCamera.value,
                    openSettings = openSettingsRequest.value,
                    onSettingsOpened = { openSettingsRequest.value = false },
                    openCamera = openCameraRequest.value,
                    onCameraOpened = { openCameraRequest.value = null },
                    appScope = lifecycleScope,
                    actions = actions
                )
            }
        }
    }

    private fun startCamera() {
        if (PermissionHelper.hasCameraPermission(this)) startAndBindRecordingService()
        else requestPermissionLauncher.launch(PermissionHelper.SETUP_PERMISSIONS)
    }

    companion object {
        const val EXTRA_OPEN_SETTINGS = "com.perch.cam.extra.OPEN_SETTINGS"
        const val EXTRA_CAMERA_ID = "com.perch.cam.extra.CAMERA_ID"
        const val EXTRA_EVENT_TIMESTAMP = "com.perch.cam.extra.EVENT_TIMESTAMP"
        const val EXTRA_SHOW_DAY = "com.perch.cam.extra.SHOW_DAY"
    }

    private fun checkAndRequestBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (e: Exception) {
                    try {
                        val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        startActivity(fallbackIntent)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun startAndBindRecordingService() {
        serviceRequested = true
        monitoringStopped.value = false
        if (!openedItself) checkAndRequestBatteryOptimization()
        RecordingService.startService(this)
        val intent = Intent(this, RecordingService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    /** Drops the binding to a service that has shut down so Android can finish destroying it. */
    private fun releaseService(stopped: Boolean) {
        if (isBound) {
            try {
                unbindService(serviceConnection)
            } catch (_: IllegalArgumentException) {
                // already unbound
            }
            isBound = false
        }
        recordingService.value = null
        serviceRequested = false
        monitoringStopped.value = stopped
    }

    override fun onStart() {
        super.onStart()
        viewer.refreshLock()
        hasCamera.value = PermissionHelper.hasCameraPermission(this)
        // Only a phone that was set up as a camera records. Opening it again after Stop, or after
        // the service died, starts it again.
        if (!serviceRequested && preferences.settingsFlow.value.role == PhoneRole.CAMERA && hasCamera.value) {
            startAndBindRecordingService()
        }
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        viewer.inPip = inPip
    }

    override fun onStop() {
        viewer.lock()
        super.onStop()
    }

    override fun onDestroy() {
        viewer.dispose()
        super.onDestroy()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }
}

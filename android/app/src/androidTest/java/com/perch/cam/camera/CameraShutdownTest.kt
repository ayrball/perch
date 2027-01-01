package com.perch.cam.camera

import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.PerchApp
import com.perch.cam.backup.BackupScheduler
import com.perch.cam.data.PerchPreferences
import com.perch.cam.detection.AlertManager
import com.perch.cam.service.ServiceLifecycleOwner
import com.perch.cam.streaming.StreamState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class CameraShutdownTest {
    @Test fun releaseBeforeProviderCallbackCannotReopenTheCamera() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Resolve CameraX first. Its listener must then be queued on the main executor.
        ProcessCameraProvider.getInstance(context).get(30, TimeUnit.SECONDS)
        val prefs = PerchPreferences(context)
        val recorder = SegmentedRecorder(context, BackupScheduler(context))
        val alerts = AlertManager(context, PerchApp.instance.database.alertDao(), prefs)
        val starts = AtomicInteger()
        lateinit var engine: CameraEngine
        try {
            instrumentation.runOnMainSync {
                val owner = ServiceLifecycleOwner()
                owner.start()
                engine = CameraEngine(context, recorder, alerts, prefs)
                engine.initialize(owner) { starts.incrementAndGet() }
                engine.release()
                owner.stop()
                engine.release()
                engine.restart()
                engine.onStreamStateChanged(StreamState.LIVE)
                engine.initialize(owner) { starts.incrementAndGet() }
            }
            instrumentation.waitForIdleSync()
            assertEquals(0, starts.get())
            assertFalse(engine.engineState.value.isInitialized)
            assertFalse(engine.engineState.value.isRecording)
            assertFalse(engine.engineState.value.isStreaming)
            assertNull(engine.currentSegmentStart)
        } finally {
            alerts.release()
        }
    }
}

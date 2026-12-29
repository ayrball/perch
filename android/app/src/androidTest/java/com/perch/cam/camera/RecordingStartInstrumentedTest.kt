package com.perch.cam.camera

import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.DiagnosticWindow
import com.perch.cam.util.RestartBackoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class RecordingStartInstrumentedTest {
    @Test fun cameraXSetupFailureRetriesOnMainWithoutPublishingAHandleOrLoggingPaths() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val handler = Handler(Looper.getMainLooper())
        val marker = UUID.randomUUID().toString()
        val file = File(instrumentation.targetContext.cacheDir, "$marker.mp4")
        val logs = DiagnosticWindow()
        val finished = CountDownLatch(1)
        val lifetime = CameraLifetime { wait, retry ->
            val task = Runnable { retry() }
            handler.postDelayed(task, wait)
            val cancel: () -> Unit = { handler.removeCallbacks(task) }
            cancel
        }
        val guard = RecordingStart(lifetime, RestartBackoff(baseMs = 100)) {
            android.util.Log.w("PerchTest", it)
        }
        var starts = 0
        var attempts = 0
        var duration: Long? = null
        fun attempt() {
            attempts++
            duration = guard.attempt(
                ownsAttempt = { true },
                prepare = { recordingOptions(file, if (attempts == 1) -1L else 60L) },
                enableAudio = { throw SecurityException(marker) },
                start = { options, audio ->
                    starts++
                    if (audio) 0L else options.durationLimitMillis
                },
                rebind = {},
                retry = { attempt(); finished.countDown() }
            )
        }
        var first: Long? = null
        var scheduled = false
        try {
            instrumentation.runOnMainSync {
                lifetime.resume()
                attempt()
                first = duration
                scheduled = lifetime.retryPending
            }
            assertNull(first)
            assertTrue(scheduled)
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertEquals(2, attempts)
            assertEquals(1, starts)
            assertEquals(60_000L, duration)
            logs.assertPrivate("Recording audio unavailable", marker)
        } finally {
            instrumentation.runOnMainSync { lifetime.release() }
        }
    }
}

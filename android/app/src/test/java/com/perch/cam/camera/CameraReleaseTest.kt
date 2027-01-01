package com.perch.cam.camera

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraReleaseTest {
    private val life = CameraLifetime { _, _ -> error("unexpected retry") }
    private val file = CameraLifetime.FinalFile()
    private val events = mutableListOf<String>()
    private val warnings = mutableListOf<String>()
    private val failures = mutableSetOf<String>()

    private fun step(name: String) {
        assertTrue(life.released)
        events.add(name)
        if (name in failures) error(name)
    }

    private inner class Worker(private val name: String) : AbstractExecutorService() {
        override fun shutdown() = step(name)
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean {
            assertEquals(2000L, unit.toMillis(timeout))
            step("$name wait")
            if ("$name interrupt" in failures) throw InterruptedException()
            return "$name timeout" !in failures
        }

        override fun shutdownNow(): MutableList<Runnable> {
            step("$name cancel")
            return mutableListOf()
        }

        override fun execute(command: Runnable) = error("unexpected work")
        override fun isShutdown() = name in events
        override fun isTerminated() = "$name wait" in events && "$name timeout" !in failures
    }

    private fun release(remove: () -> Unit = { step("observer") }) {
        life.shutdownCamera(
            finalFile = file,
            detach = { step("detach") },
            stopRecording = {
                step("stop")
                file.tryStop { if ("stop failed" in failures) error("stop failed") }
            },
            removeObserver = remove,
            unbind = { step("unbind") },
            clearReferences = { step("clear") },
            analysis = Worker("analysis"),
            detection = Worker("detection"),
            resetState = { step("reset") },
            warn = { warnings.add(it) }
        )
    }

    private fun finish() = file.onFinalize { step(if (it) "keep" else "normal") }

    private val ordered = listOf(
        "detach", "stop", "observer", "unbind", "clear",
        "analysis", "analysis wait", "detection", "detection wait", "reset"
    )

    @Test fun bothCameraFailuresStillDrainAndDeliverLateFinalizeOnlyOnce() {
        failures.addAll(listOf("observer", "unbind"))
        release()
        release()
        assertEquals(ordered, events)
        assertEquals(listOf("observer", "unbind"), warnings)
        finish()
        finish()
        assertEquals(ordered + "keep", events)
    }

    @Test fun observerFailureAloneStillUnbindsAndKeepsLateClip() {
        failures.add("observer")
        release()
        finish()
        assertEquals(ordered + "keep", events)
    }

    @Test fun unbindFailureAloneKeepsAnAlreadyFinalizedClipAfterBothWorkers() {
        failures.add("unbind")
        finish()
        release()
        assertEquals(ordered + "keep", events)
    }

    @Test fun failedPauseSurvivesNoOpStopAndLateFinalizeWithoutAffectingNextFile() {
        life.resume()
        life.pause()
        assertFalse(file.tryStop { error("CameraX stop failed") })
        release()
        finish()
        assertEquals(ordered + "keep", events)

        val next = CameraLifetime.FinalFile()
        next.onDrained(true)
        next.onFinalize { step(if (it) "keep" else "normal") }
        assertEquals(ordered + listOf("keep", "normal"), events)
    }

    @Test fun failedRecordingStopKeepsTheClip() {
        failures.add("stop failed")
        release()
        finish()
        assertEquals(ordered + "keep", events)
    }

    @Test fun workerFailuresStillAttemptCancellationAndFinishShutdown() {
        failures.addAll(listOf("analysis", "analysis cancel", "detection wait", "detection cancel"))
        finish()
        release()
        assertEquals(
            ordered.take(5) + listOf(
                "analysis", "analysis cancel", "detection", "detection wait", "detection cancel", "reset", "keep"
            ), events
        )
    }

    @Test fun analysisTimeoutAloneKeepsLateClip() {
        failures.add("analysis timeout")
        release()
        finish()
        assertEquals(ordered.take(7) + "analysis cancel" + ordered.drop(7) + "keep", events)
    }

    @Test fun detectionInterruptRestoresInterruptAndKeepsClip() {
        assertFalse(Thread.currentThread().isInterrupted)
        try {
            failures.add("detection interrupt")
            release()
            assertTrue(Thread.currentThread().isInterrupted)
            finish()
            assertEquals(ordered.dropLast(1) + listOf("detection cancel", "reset", "keep"), events)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun successfulReleaseLeavesNormalPolicyForLateFinalize() {
        release()
        finish()
        assertEquals(ordered + "normal", events)
        assertTrue(warnings.isEmpty())
    }

    @Test fun fatalErrorsPropagate() {
        assertThrows(LinkageError::class.java) { release { throw LinkageError() } }
    }
}

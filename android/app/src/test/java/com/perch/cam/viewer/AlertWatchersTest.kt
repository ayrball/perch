package com.perch.cam.viewer

import com.perch.cam.data.PerchSettings
import com.perch.cam.data.PhoneRole
import com.perch.cam.data.ViewerAlerts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AlertWatchersTest {
    private val camera = PairedCamera("front", "Door", 80, "test-only", listOf("localhost"))
    private val state = CameraListState(CameraSnapshot(listOf(camera), AlertCameraIds(listOf(camera.id))))
    private val viewer = PerchSettings(role = PhoneRole.VIEWER, viewerAlerts = ViewerAlerts.ALL)
    private val settings = MutableStateFlow(viewer)
    private val started = mutableListOf<AlertPairing>()
    private val jobs = mutableListOf<Job>()
    private val counts = mutableListOf<Int>()
    private var lastStart = 0

    private fun TestScope.observe(
        source: CameraListState = state,
        onStop: suspend () -> Unit = {}
    ): AlertWatchers {
        val observer = AlertWatchers(backgroundScope, source.snapshots, settings, {}, { counts.add(it) }, {}) { pairing, _ ->
            started.add(pairing)
            jobs.add(currentCoroutineContext().job)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { onStop() }
            }
        }
        observer.start(++lastStart)
        runCurrent()
        return observer
    }

    private fun add(next: PairedCamera) {
        assertEquals(CameraStore.Addition.ADDED, state.add(next, { _, _ -> }) {})
    }

    @Test fun conflatedTokenServiceAndRemovalReversalsPermanentlyInvalidateOldWork() = runTest {
        observe()
        val changes = listOf<() -> Unit>(
            { add(camera.copy(token = "other-test")) },
            { state.edit(refreshPairing(camera.id, camera.token, camera.name, camera.hosts, "other")) {} },
            { state.edit({ emptyList() }) {} }
        )
        for ((index, change) in changes.withIndex()) {
            val old = started[index]
            val before = state.snapshots.value.access
            val picture = old.fetchSnapshot(camera.id) {
                change()
                add(camera)
                "old picture"
            }
            // The test dispatcher has not run the collector since either edit.
            assertEquals(index + 1, started.size)
            assertEquals(listOf(camera), state.cameras.value)
            assertNotSame(before[camera.id], state.snapshots.value.access[camera.id])
            assertFalse(before.toString().contains(camera.token))
            assertThrows(CancellationException::class.java) { old.commit { fail(picture) } }
            assertThrows(CancellationException::class.java) { old.current() }
            try {
                old.saveSeen(9) { fail("Stale cursor") }
                fail("Accepted old cursor")
            } catch (_: CancellationException) {
                // No publication, even before the watcher job is cancelled.
            }
            runCurrent()
            assertTrue(jobs[index].isCancelled)
            assertEquals(index + 2, started.size)
            assertEquals(camera, started.last().current())
        }
    }

    @Test fun refreshAndRepeatedStartsKeepHealthyJobsAndRepairOnlyCancelledOnes() = runTest {
        add(camera.copy(id = "other"))
        val observer = observe()
        val healthy = jobs.first()
        val moved = camera.copy(name = "Porch", hosts = listOf("new"))
        add(moved)
        repeat(3) {
            observer.start(++lastStart)
            runCurrent()
        }
        assertEquals(2, started.size)
        assertEquals(moved, started.first().current())
        jobs.last().cancel()
        runCurrent()
        observer.start(++lastStart)
        runCurrent()
        assertEquals(listOf("front", "other", "other"), started.map { it.id })
        assertTrue(healthy.isActive)
        assertTrue(jobs.last().isActive)
    }

    @Test fun emptyResultCannotStopANewerStart() = runTest {
        val stops = mutableListOf<Int>()
        var stopped = false
        lateinit var observer: AlertWatchers
        observer = AlertWatchers(
            backgroundScope, state.snapshots, settings, remove = {},
            count = { size ->
                counts.add(size)
                if (size == 0) {
                    // Android delivers a new start after the empty read but before stopSelfResult.
                    add(camera)
                    observer.start(++lastStart)
                }
            },
            stop = { id ->
                stops.add(id)
                if (id == lastStart) stopped = true
            },
            watch = { _, _ ->
                jobs.add(currentCoroutineContext().job)
                awaitCancellation()
            }
        )
        observer.start(++lastStart)
        runCurrent()
        state.edit({ emptyList() }) {}
        runCurrent()
        assertEquals(listOf(1, 0, 1), counts)
        assertEquals(listOf(1), stops)
        assertEquals(2, lastStart)
        assertFalse(stopped)
        assertTrue(jobs.first().isCancelled)
        assertTrue(jobs.last().isActive)
    }

    @Test fun missedOffOnIsRetryableWithoutAnotherStart() = runTest {
        observe()
        val active = started.single()
        settings.value = viewer.copy(viewerAlerts = ViewerAlerts.OFF)
        assertThrows(IOException::class.java) { active.current() }
        settings.value = viewer
        runCurrent()
        assertSame(active, started.single())
        assertTrue(jobs.single().isActive)
        assertEquals(camera, active.current())
    }

    @Test fun reenableDuringCancellationRechecksBeforeStoppingService() = runTest {
        val release = CompletableDeferred<Unit>()
        val observer = observe { release.await() }
        try {
            settings.value = viewer.copy(viewerAlerts = ViewerAlerts.OFF)
            runCurrent()
            assertTrue(jobs.single().isCancelled)
            settings.value = viewer
            observer.start(++lastStart)
        } finally {
            release.complete(Unit)
        }
        runCurrent()
        assertFalse(counts.contains(0))
        assertEquals(2, started.size)
        assertTrue(jobs.last().isActive)
    }

    @Test fun recoveryKeepsExistingAccessAndStartsOnlyTheMissingCamera() = runTest {
        val row = """{"v":1,"id":"front","port":80,"token":"test-only","hosts":["localhost"]}"""
        val recovering = CameraListState(readCameraSnapshot("saved") { """{"cameras":[$row,{"id":"back"}]}""" })
        val observer = observe(recovering)
        val original = started.single()
        val back = row.replace("front", "back")
        recovering.retry({ "saved" }) { """{"cameras":[$row,$back]}""" }
        runCurrent()
        assertEquals(camera.id, original.current().id)
        assertEquals(listOf("front", "back"), started.map { it.id })
        observer.start(++lastStart)
        runCurrent()
        assertEquals(2, jobs.size)
        assertTrue(jobs.all { it.isActive })
    }
}

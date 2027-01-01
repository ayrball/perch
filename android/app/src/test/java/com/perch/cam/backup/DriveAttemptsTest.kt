package com.perch.cam.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveAttemptsTest {
    private val attempts = DriveAttempts<String>()
    private val writes = mutableListOf<String>()

    private fun launchIntent(id: String): String? {
        var opened: String? = null
        assertTrue(attempts.launchIfNeeded(id, { opened = it }) { error(it) })
        return opened
    }

    @Test
    fun unavailablePickerReleasesBusyStateAndAllowsRetry() {
        val id = attempts.beginPicker { throw IllegalStateException("private details") }
        assertTrue(attempts.launchIfNeeded(id, { error("unexpected launch") }) { writes.add(it) })
        assertNull(attempts.active.value)
        assertEquals(listOf("Could not open Google Drive sign-in. Try again."), writes)
        assertEquals("retry", launchIntent(attempts.beginPicker { "retry" }))
    }

    @Test
    fun pickerAndConsentLaunchFailuresIgnoreLateResults() {
        for (name in listOf(null, "camera")) {
            val id = attempts.begin(name, "intent")
            assertTrue(attempts.launchIfNeeded(id, { throw SecurityException("private details") }) { writes.add(it) })
            assertNull(attempts.active.value)
            assertNull(attempts.result(id, true, "late") { error("stale denial") })
        }
        assertEquals(List(2) { "Could not open Google Drive sign-in. Try again." }, writes)
    }

    @Test
    fun lateLaunchFailureCannotClearNewAttemptOrReportAfterDisconnect() {
        val first = attempts.beginPicker { "pick" }
        var next = ""
        attempts.launchIfNeeded(first, {
            next = attempts.begin("camera", "consent")
            error("late picker failure")
        }) { writes.add(it) }
        assertEquals(next, attempts.active.value)
        attempts.launchIfNeeded(next, {
            attempts.disconnect {}
            error("late consent failure")
        }) { writes.add(it) }
        assertNull(attempts.active.value)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun pickerCreationAndLaunchPropagateCancellationWithoutAnErrorMessage() {
        for (cancelCreation in listOf(true, false)) {
            val cancelled = CancellationException("cancelled")
            val id = attempts.beginPicker { if (cancelCreation) throw cancelled else "pick" }
            val thrown = runCatching {
                attempts.launchIfNeeded(id, { throw cancelled }) { writes.add(it) }
            }.exceptionOrNull()
            assertSame(cancelled, thrown)
            assertNull(attempts.active.value)
            assertTrue(writes.isEmpty())
        }
    }

    private fun commit(name: String, response: String) {
        writes.addAll(listOf("settings $name", "status $response", "jobs"))
    }

    @Test
    fun disconnectWhileVerifyingSuppressesAllWrites() = runTest {
        val id = attempts.begin("camera")
        val reply = CompletableDeferred<String>()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            attempts.verify(id, { reply.await() }, ::commit)
        }
        attempts.disconnect { writes.add("disconnect") }
        reply.complete("late")
        pending.join()
        assertEquals(listOf("disconnect"), writes)
        assertNull(attempts.active.value)
    }

    @Test
    fun newerVerificationWinsEvenForSameAccountAndDuplicateSubmits() = runTest {
        val first = attempts.begin("camera")
        val reply = CompletableDeferred<String>()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            attempts.verify(first, { reply.await() }, ::commit)
        }
        attempts.verify(first, { error("duplicate verification") }, ::commit)
        val second = attempts.begin("camera")
        attempts.verify(second, { "new" }, ::commit)
        reply.complete("old")
        pending.join()
        assertEquals(listOf("settings camera", "status new", "jobs"), writes)
    }

    @Test
    fun stalePickerAndConsentCannotResumeOrRejectANewerRequest() {
        for (name in listOf(null, "camera")) {
            for (disconnect in listOf(false, true)) {
                val old = attempts.begin(name, "old")
                assertEquals("old", launchIntent(old))
                if (disconnect) {
                    attempts.disconnect {}
                    assertNull(attempts.result(old, true, "late") { error("stale denial") })
                }
                val next = attempts.begin(name, "new")
                assertEquals("new", launchIntent(next))
                assertNull(attempts.result(old, true, "late") { error("stale denial") })
                assertNull(attempts.result(old, false, null) { error("stale denial") })
                assertEquals(next, attempts.active.value)
                assertTrue(attempts.result(next, true, "chosen") {} != null)
            }
        }
    }

    @Test
    fun repeatedPermissionRequestStopsUntilManualSignInForPickerAndReauthorization() = runTest {
        for (usePicker in listOf(true, false)) {
            val name = "private-account"
            val requests = mutableListOf<String>()
            val errors = mutableListOf<String>()
            writes.clear()

            fun signIn(): String {
                if (!usePicker) return attempts.begin(name)
                val picker = attempts.beginPicker { "picker" }
                assertEquals("picker", launchIntent(picker))
                return requireNotNull(attempts.result(picker, true, name) {})
            }

            suspend fun verify(id: String, response: DriveResult<String>, intent: String? = null) {
                attempts.verifySignIn(
                    id,
                    check = { response },
                    consentIntent = { intent },
                    consent = { requests.add(it) },
                    error = { errors.add(it) },
                    success = ::commit
                )
            }

            suspend fun approve(): String {
                val verification = signIn()
                verify(verification, DriveResult.AuthRequired(null), "permission")
                val consent = requests.last()
                assertEquals("permission", launchIntent(consent))
                assertNull(launchIntent(consent))
                val retry = requireNotNull(attempts.result(consent, true, "other") {})
                assertNull(attempts.result(consent, true, "other") {})
                assertEquals(3, setOf(verification, consent, retry).size)
                return retry
            }

            val retry = approve()
            verify(retry, DriveResult.AuthRequired(null), "private-intent")
            assertNull(attempts.active.value)
            assertEquals(1, requests.size)
            assertEquals(listOf("Google Drive still needs permission. Try signing in again."), errors)
            assertTrue(writes.isEmpty())

            val recovery = approve()
            attempts.verify(retry, { error("stale verification") }, ::commit)
            verify(recovery, DriveResult.Success("healthy"))
            assertEquals(2, requests.distinct().size)
            assertEquals(1, errors.size)
            assertEquals(listOf("settings $name", "status healthy", "jobs"), writes)
            assertNull(attempts.active.value)
        }
    }

    @Test
    fun restoredViewerConsentUsesOriginalAccountOnceWithoutRelaunch() = runTest {
        val first = attempts.begin("viewer")
        attempts.verify(first, { "consent" }) { name, intent -> attempts.begin(name, intent) }
        val savedId = requireNotNull(attempts.active.value)
        assertEquals("consent", launchIntent(savedId))
        // The restored screen knows only the ID. A result cannot substitute another name.
        assertNull(launchIntent(savedId))
        val retry = requireNotNull(attempts.result(savedId, true, "other") {})
        assertNull(attempts.result(savedId, true, "other") {})
        attempts.verify(retry, { "healthy" }, ::commit)
        assertEquals(listOf("settings viewer", "status healthy", "jobs"), writes)
    }

    @Test
    fun cancelledPickerAndDeniedConsentReleaseBusyState() {
        val picker = attempts.begin(null, "pick")
        launchIntent(picker)
        assertNull(attempts.result(picker, false, "ignored") { error("picker denial") })
        assertNull(attempts.active.value)
        val consent = attempts.begin("camera", "approve")
        launchIntent(consent)
        assertNull(attempts.result(consent, false, null) { writes.add("denied") })
        assertEquals(listOf("denied"), writes)
        assertNull(attempts.active.value)
    }

    @Test
    fun cancellationPropagatesEvenIfVerificationReturnsSuccess() = runTest {
        val cancelled = CancellationException("cancelled")
        for (throws in listOf(true, false)) {
            val id = attempts.begin("camera")
            var caught: CancellationException? = null
            launch {
                try {
                    attempts.verify(id, {
                        if (throws) throw cancelled
                        currentCoroutineContext().cancel(cancelled)
                        "late"
                    }, ::commit)
                } catch (e: CancellationException) {
                    caught = e
                    throw e
                }
            }.join()
            assertSame(cancelled, caught)
            assertNull(attempts.active.value)
            assertTrue(writes.isEmpty())
        }
    }
}

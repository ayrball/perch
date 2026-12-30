package com.perch.cam.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SpeechEngineTest {
    private val engine = Any()
    private val events = mutableListOf<String>()
    private lateinit var ready: CompletableDeferred<Boolean>
    private val speech = SpeechEngine<Any>(
        stopEngine = { events.add("stop"); error("stop failed") },
        shutdownEngine = { assertSame(engine, it); events.add("shutdown") },
        warn = { events.add(it) }
    )

    private suspend fun start(): Any? = speech.acquire(
        create = { ready = it; events.add("create"); engine },
        configure = { events.add("configure") }
    )

    @Test fun cancellationWhileWaitingClosesUnadoptedEngineOnce() = runTest {
        val starting = async(start = CoroutineStart.UNDISPATCHED) { start() }
        starting.cancelAndJoin()
        ready.complete(true)
        speech.release()
        assertEquals(listOf("create", "shutdown"), events)
    }

    @Test fun releaseDuringStartupPreventsLateAdoptionOrRestart() = runTest {
        val starting = async(start = CoroutineStart.UNDISPATCHED) { start() }
        speech.release()
        ready.complete(true)
        assertNull(starting.await())
        assertNull(start())
        assertEquals(listOf("create", "shutdown"), events)
    }

    @Test fun releaseAfterReadyBeforeResumptionRejectsEngine() = runTest {
        val starting = async(start = CoroutineStart.UNDISPATCHED) { start() }
        ready.complete(true)
        speech.release()
        assertNull(starting.await())
        assertEquals(listOf("create", "shutdown"), events)
    }

    @Test fun stopFailureDoesNotPreventShutdownOrClearance() = runTest {
        val starting = async(start = CoroutineStart.UNDISPATCHED) { start() }
        ready.complete(true)
        assertSame(engine, starting.await())
        repeat(2) { speech.release() }
        speech.stop()
        assertNull(start())
        assertEquals(listOf("create", "configure", "stop", "Could not stop speech", "shutdown"), events)
    }

    @Test fun fatalConfigurationErrorEscapesAfterCleanup() = runTest {
        val fatal = AssertionError("configuration")
        try {
            speech.acquire({ it.complete(true); engine }, { throw fatal })
            throw AssertionError("fatal error was suppressed")
        } catch (e: AssertionError) {
            assertSame(fatal, e)
        }
        assertEquals(listOf("shutdown"), events)
    }
}

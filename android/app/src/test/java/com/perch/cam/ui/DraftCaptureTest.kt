package com.perch.cam.ui

import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.VisitorFiles
import com.perch.cam.voice.VisitorRecorder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DraftCaptureTest {
    @get:Rule val temp = TemporaryFolder()

    private class Recorder(
        private val ui: Thread,
        private val elapsed: () -> Int = { 2 }
    ) : VisitorRecorder {
        override val loudest = 0
        override val seconds get() = elapsed()
        val stopped = CountDownLatch(1)
        var starts = 0
        var stops = 0
        override fun measure() = Unit
        override fun start(reserved: VisitorFiles.Reserved): Boolean {
            assertNotSame(ui, Thread.currentThread())
            starts++
            reserved.file.writeBytes(byteArrayOf(1, 2))
            return true
        }
        override fun stop(): Boolean {
            assertNotSame(ui, Thread.currentThread())
            stops++
            stopped.countDown()
            return true
        }
    }

    @Test fun stopDeliversOnceAfterCleanup() = exerciseRecording(cancel = false)

    @Test fun cancellationStopsAndDiscardsWithoutDelivery() = exerciseRecording(cancel = true)

    private fun exerciseRecording(cancel: Boolean) = runBlocking {
        val ui = Thread.currentThread()
        val recorder = Recorder(ui)
        val dir = temp.root.canonicalFile
        val capture = DraftCapture(recorder) {
            assertNotSame(ui, Thread.currentThread())
            VisitorFiles.reserve(dir)
        }
        var delivered = 0
        withTimeout(5000L) {
            coroutineScope {
                capture.start(this, {
                    assertSame(ui, Thread.currentThread())
                    if (cancel) capture.cancel() else {
                        capture.stop()
                        capture.stop()
                    }
                }, {
                    assertSame(ui, Thread.currentThread())
                    assertEquals(0, dir.listFiles()!!.size)
                    assertArrayEquals(byteArrayOf(1, 2), it.audio)
                    assertEquals(2, it.seconds)
                    delivered++
                }, { error(it) })
            }
        }
        assertFalse(capture.recording)
        assertEquals(1, recorder.starts)
        assertEquals(1, recorder.stops)
        assertEquals(if (cancel) 0 else 1, delivered)
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun timeLimitStopsRecorderWhileUiIsBlocked() = runBlocking {
        val ui = Thread.currentThread()
        var polls = 0
        val recorder = Recorder(ui) {
            if (++polls == 1) MessageStore.MAX_SECONDS - 1 else MessageStore.MAX_SECONDS
        }
        val dir = temp.root.canonicalFile
        val capture = DraftCapture(recorder) { VisitorFiles.reserve(dir) }
        var delivered = 0
        coroutineScope {
            capture.start(this, { error("Stale tick after stop") }, {
                assertSame(ui, Thread.currentThread())
                assertEquals(MessageStore.MAX_SECONDS, it.seconds)
                delivered++
            }, { error(it) })
            // Block the UI event loop until the IO coroutine stops the recorder.
            assertTrue("Recorder waited for UI", recorder.stopped.await(5, TimeUnit.SECONDS))
            assertEquals(0, delivered)
        }
        assertEquals(1, recorder.stops)
        assertEquals(1, delivered)
        assertFalse(capture.recording)
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun cancelDuringReservationNeverStartsMicrophone() = runBlocking {
        val recorder = Recorder(Thread.currentThread())
        val dir = temp.root.canonicalFile
        val reserved = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val capture = DraftCapture(recorder) {
            val draft = checkNotNull(VisitorFiles.reserve(dir))
            reserved.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            draft
        }
        withTimeout(5000L) {
            coroutineScope {
                capture.start(this, { error("Unexpected tick") }, { error("Unexpected draft") }, { error(it) })
                try {
                    reserved.await()
                    capture.cancel()
                } finally {
                    release.countDown()
                }
            }
        }
        assertFalse(capture.recording)
        assertEquals(0, recorder.starts)
        assertEquals(0, dir.listFiles()!!.size)
    }
}

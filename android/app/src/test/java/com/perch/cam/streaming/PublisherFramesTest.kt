package com.perch.cam.streaming

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class PublisherFramesTest {
    private val released = AtomicInteger()
    private val frames = PublisherFrames<Any> { released.incrementAndGet() }
    private val owner = frames.start()!!
    private val source = Any().also { assertTrue(frames.publish(owner, it)) }

    @Test(timeout = 10_000)
    fun releaseDuringConversionDropsLateFrame() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val sent = AtomicInteger()
        val worker = thread(isDaemon = true) {
            frames.withFrame { target ->
                entered.countDown()
                resume.await(5, TimeUnit.SECONDS)
                frames.deliver(target) { sent.incrementAndGet() }
            }
        }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            frames.release()
            assertEquals(0, released.get())
            assertFalse(frames.publish(owner, source))
        } finally {
            resume.countDown()
            worker.join(3000)
        }
        assertFalse(worker.isAlive)
        assertEquals(0, sent.get())
        assertEquals(1, released.get())
        assertNull(frames.start())
        frames.release()
        assertEquals(1, released.get())
    }

    @Test fun disposalCannotPassAnActiveDelivery() {
        lateinit var done: kotlinx.coroutines.Deferred<Unit>
        frames.withFrame { target ->
            frames.deliver(target) {
                frames.stop()
                done = requireNotNull(frames.detach(source))
                assertFalse(done.isCompleted)
                frames.release()
                assertEquals(0, released.get())
            }
            assertTrue(done.isCompleted)
        }
        assertEquals(1, released.get())
    }

    @Test fun replacingAStreamRejectsItsOldOwnerAndOldFrames() {
        val next = Any()
        frames.withFrame { target ->
            val run = frames.start()!!
            assertTrue(frames.publish(run, next))
            assertFalse(frames.publish(owner, source))
            assertNull(frames.detach(source))
            frames.deliver(target) { fail("stale delivery") }
        }
        var sent: Any? = null
        frames.withFrame { target -> frames.deliver(target) { sent = it } }
        assertSame(next, sent)
    }
}

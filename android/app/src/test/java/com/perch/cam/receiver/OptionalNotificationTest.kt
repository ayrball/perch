package com.perch.cam.receiver

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class OptionalNotificationTest {
    @Test fun resumeFailuresDoNotInterruptRecoveryOrCleanup() {
        val steps = mutableListOf<String>()
        optionalNotification {
            steps.add("setup")
            throw IllegalStateException("Pending intent unavailable")
        }
        steps.add("hands-free open")
        optionalNotification {
            steps.add("post")
            throw SecurityException("Post denied")
        }
        steps.add("cleanup")
        optionalNotification {
            steps.add("cancel")
            throw Exception("Notification manager unavailable")
        }
        steps.add("reclaim")
        assertEquals(listOf("setup", "hands-free open", "post", "cleanup", "cancel", "reclaim"), steps)
    }

    @Test fun failedStatusUpdateStillAllowsHeartbeatAndNextUpdate() {
        val steps = mutableListOf<String>()
        repeat(2) { tick ->
            optionalNotification {
                steps.add("update $tick")
                if (tick == 0) throw SecurityException("Update denied")
            }
            steps.add("heartbeat $tick")
        }
        assertEquals(listOf("update 0", "heartbeat 0", "update 1", "heartbeat 1"), steps)
    }

    @Test fun cancellationAndFatalErrorsPropagateEvenWhenWrapped() {
        for (failure in listOf(CancellationException("Stopped"), AssertionError("Fatal"))) {
            for (thrown in listOf(failure, RuntimeException(failure))) {
                assertSame(failure, assertThrows(Throwable::class.java) {
                    optionalNotification { throw thrown }
                })
            }
        }
    }
}

package com.perch.cam.ui

import android.os.Looper
import androidx.compose.runtime.saveable.SaverScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RecoveryLifecycleTest {
    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    @Test fun waitsInBackgroundAndLaunchesOnlyOnceOnResume() = runBlocking(Dispatchers.Main.immediate) {
        val owner = Owner()
        val lifecycle = owner.lifecycle
        lifecycle.currentState = Lifecycle.State.CREATED
        var launches = 0
        val picker = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.launchRecoveryPicker {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                assertEquals(Lifecycle.State.RESUMED, lifecycle.currentState)
                launches++
            }
        }
        assertTrue(picker.isActive)
        assertEquals(0, launches)
        lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(0, launches)
        lifecycle.currentState = Lifecycle.State.RESUMED
        withTimeout(5_000) { picker.join() }
        assertEquals(1, launches)
        lifecycle.currentState = Lifecycle.State.STARTED
        lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(1, launches)
        lifecycle.currentState = Lifecycle.State.DESTROYED
    }

    @Test fun destroyedBeforeResumeCancelsWithoutLaunching() = runBlocking(Dispatchers.Main.immediate) {
        val owner = Owner()
        val lifecycle = owner.lifecycle
        lifecycle.currentState = Lifecycle.State.STARTED
        var launches = 0
        val picker = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.launchRecoveryPicker { launches++ }
        }
        assertTrue(picker.isActive)
        lifecycle.currentState = Lifecycle.State.DESTROYED
        withTimeout(5_000) { picker.join() }
        assertTrue(picker.isCancelled)
        assertEquals(0, launches)
    }

    @Test fun recreationRestoresOnlyAnInterruptionForPendingRecovery() {
        val scope = object : SaverScope {
            override fun canBeSaved(value: Any) = value is Boolean
        }
        val status = RecoveryStatus()
        status.pending.value = true
        status.message.value = "Saving MP4…"
        with(RecoveryStatus.saver) {
            val saved = checkNotNull(scope.save(status))
            assertTrue(saved)
            val restored = checkNotNull(restore(saved))
            assertEquals("Recovery interrupted. Select the encrypted file again.", restored.message.value)

            status.pending.value = false
            val finished = checkNotNull(scope.save(status))
            assertFalse(finished)
            assertEquals("", checkNotNull(restore(finished)).message.value)
        }
    }
}

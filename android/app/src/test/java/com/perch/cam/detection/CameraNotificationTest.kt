package com.perch.cam.detection

import android.os.TransactionTooLargeException
import com.perch.cam.data.AlertEvent
import com.perch.cam.data.AlertType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraNotificationTest {
    private suspend fun deliver(
        allowed: () -> Boolean = { true },
        builder: () -> StringBuilder = { StringBuilder() },
        picture: ((StringBuilder) -> String?)? = { it.append("picture").toString() },
        text: (StringBuilder, Boolean) -> String = { base, _ -> base.append("text").toString() },
        post: (String) -> Unit
    ) = AlertManager.deliverNotification(allowed, builder, picture, text, post)

    @Test fun failedPostLeavesSavedEventsAndLaterAlertsIntact() = runBlocking {
        val saved = mutableListOf<Long>()
        val saver = AlertManager.AlertSaver({ saved.size + 1L }) { saved.add(it.id) }
        val attempts = mutableListOf<String>()
        repeat(2) { index ->
            saver.save(AlertEvent(type = AlertType.MOTION, title = "Motion", description = ""))
            deliver {
                attempts.add(it)
                if (index == 0) error("Post failed")
            }
        }
        assertEquals(listOf(1L, 2L), saved)
        assertEquals(listOf("picture", "picture"), attempts)
    }

    @Test fun brokenPictureUsesCleanTextBuilderAndMissingPicturePostsOnlyText() = runBlocking {
        val attempts = mutableListOf<String>()
        deliver(picture = {
            it.append("partial icon")
            error("Style failed")
        }) { attempts.add(it) }
        deliver(picture = { null }) { attempts.add(it) }
        assertEquals(listOf("text", "text"), attempts)
    }

    @Test fun wrappedOversizeGetsOnlyOneFallbackEvenWhenTextFails() = runBlocking {
        val attempts = mutableListOf<String>()
        deliver {
            attempts.add(it)
            throw RuntimeException(TransactionTooLargeException())
        }
        assertEquals(listOf("picture", "text"), attempts)
    }

    @Test fun onlyFailedPicturePostSuppressesRepeatSoundAndVibration() = runBlocking {
        val flags = mutableListOf<Boolean>()
        val text: (StringBuilder, Boolean) -> String = { _, onlyAlertOnce ->
            flags.add(onlyAlertOnce)
            "text"
        }
        deliver(text = text) {
            if (it == "picture") throw TransactionTooLargeException()
        }
        deliver(picture = null, text = text) {}
        deliver(picture = { throw TransactionTooLargeException() }, text = text) {}
        deliver(picture = { null }, text = text) {}
        assertEquals(listOf(true, false, false, false), flags)
    }

    @Test fun revokedAccessDuringDecodeOrTextPreparationStopsPosting() = runBlocking {
        var allowed = true
        deliver(allowed = { allowed }, picture = {
            allowed = false
            "picture"
        }) { throw AssertionError("Posted after decode") }

        allowed = true
        deliver(allowed = { allowed }, picture = null, text = { _, _ ->
            allowed = false
            "text"
        }) { throw AssertionError("Posted after text preparation") }
    }

    @Test fun cancellationDuringFinalAccessCheckStopsPosting() = runBlocking {
        for (withPicture in listOf(true, false)) {
            val job = launch {
                var checks = 0
                deliver(allowed = {
                    if (++checks == 2) cancel()
                    true
                }, picture = if (withPicture) { _ -> "picture" } else null) {
                    throw AssertionError("Posted after cancellation")
                }
            }
            job.join()
            assertTrue(job.isCancelled)
        }
    }

    @Test fun deniedAccessAndTextOnlyFailureNeverRetry() = runBlocking {
        val attempts = mutableListOf<String>()
        deliver(allowed = { false }) { attempts.add(it) }
        deliver(picture = { throw SecurityException() }) { attempts.add(it) }
        deliver {
            attempts.add(it)
            throw RuntimeException(SecurityException())
        }
        assertEquals(listOf("picture"), attempts)
        deliver(picture = null) {
            attempts.add(it)
            throw TransactionTooLargeException()
        }
        assertEquals(listOf("picture", "text"), attempts)
    }

    @Test fun fallbackRechecksAccessAndSetupFailuresDoNotRetry() = runBlocking {
        var allowed = true
        var builds = 0
        deliver(allowed = { allowed }, picture = {
            allowed = false
            null
        }) { throw AssertionError("Access revoked") }
        deliver(builder = { builds++; error("Setup failed") }) { throw AssertionError() }
        deliver(picture = null, text = { _, _ -> builds++; error("Text failed") }) { throw AssertionError() }
        assertEquals(2, builds)
    }

    @Test fun cancellationAndFatalErrorsPropagate() = runBlocking {
        val cancelled = CancellationException("Released")
        val fatal = AssertionError("Fatal")
        assertSame(cancelled, runCatching { deliver(picture = { throw cancelled }) {} }.exceptionOrNull())
        assertSame(cancelled, runCatching { deliver { throw cancelled } }.exceptionOrNull())
        assertSame(cancelled, runCatching { deliver(picture = null) { throw RuntimeException(cancelled) } }.exceptionOrNull())
        assertSame(fatal, runCatching { deliver { throw fatal } }.exceptionOrNull())
    }

    @Test fun cancellationDuringPostStopsFallback() = runBlocking {
        val attempts = mutableListOf<String>()
        val job = launch {
            deliver {
                attempts.add(it)
                cancel()
                throw TransactionTooLargeException()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("picture"), attempts)
    }
}

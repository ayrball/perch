package com.perch.cam.backup

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Real Android resolver and descriptors, synthetic clips only. No Drive account or saved keys. */
class DocumentRecoveryTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = Files.createTempDirectory(app.cacheDir.toPath(), "perch-restore").toFile()
    private val key = ProtectedClip.decode(ProtectedClip.newCode())
    private val original = ByteArray(1_048_653) { (it % 241).toByte() }
    private val input = File(dir, "test.perch").apply {
        outputStream().use { ProtectedClip.encrypt(original.inputStream(), it, original.size.toLong(), key) }
    }
    private val result = File(dir, "output.mp4")

    @After fun cleanup() {
        key.fill(0)
        val leaked = dir.listFiles().orEmpty().filter { it.name.startsWith("recover-") }
        leaked.forEach { it.delete() }
        input.delete()
        result.delete()
        dir.delete()
        assertTrue("Temporary copy survived recovery", leaked.isEmpty())
    }

    private suspend fun recover(picker: suspend () -> Uri?) =
        recoverDocument(app.contentResolver, dir, Uri.fromFile(input), key, picker)

    @Test fun recoversTwoChunksFromOneProviderRead() = runBlocking {
        assertTrue(recover {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            // The original may disappear while the user chooses where to save.
            assertTrue(input.delete())
            Uri.fromFile(result)
        })
        assertArrayEquals(original, result.readBytes())
    }

    @Test fun failedVerificationDoesNotLaunchThePicker() = runBlocking {
        val bytes = input.readBytes()
        input.writeBytes(bytes.copyOf(bytes.size - 1))
        var asked = false
        val outcome = runCatching { recover { asked = true; Uri.fromFile(result) } }
        assertTrue(outcome.isFailure)
        assertFalse(asked)
        assertFalse(result.exists())
    }

    @Test fun cancelledPickerLeavesNoOutput() = runBlocking {
        assertFalse(recover { null })
        assertFalse(result.exists())
    }

    @Test fun leavingSettingsWhilePickingReleasesTheCache() = runBlocking {
        val launched = CompletableDeferred<Unit>()
        val job = launch { recover { launched.complete(Unit); kotlinx.coroutines.awaitCancellation() } }
        withTimeout(10_000) { launched.await() }
        job.cancelAndJoin()
        assertFalse(result.exists())
    }

    @Test fun inputCannotAlsoBeTheDestination() = runBlocking {
        val before = input.readBytes()
        val failed = runCatching { recover { Uri.fromFile(input) } }
        assertTrue(failed.exceptionOrNull() is IllegalArgumentException)
        assertArrayEquals(before, input.readBytes())
    }

    @Test fun aCancelledWriterDoesNotLeaveTheFirstChunkInALocalDocument() = runBlocking {
        val job = launch {
            ParcelFileDescriptor.open(result,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use { fd ->
                writeRecovered(fd) { output ->
                    output.write(original, 0, 4096)
                    cancel("Left recovery")
                    ensureActive()
                }
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(result.exists())
        assertEquals(0L, result.length())
    }

    private fun provider(open: (String) -> ParcelFileDescriptor) =
        object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "video/mp4"
            override fun openFile(uri: Uri, mode: String) = open(mode)
            override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, order: String?) = null
            override fun insert(uri: Uri, values: ContentValues?) = error("Unexpected insert")
            override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = error("Unexpected update")
            override fun delete(uri: Uri, s: String?, a: Array<out String>?) = error("Unexpected delete")
        }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun providerPipesRecoverBothChunksWithoutSeeking() = runBlocking {
        val (source, producer) = ParcelFileDescriptor.createReliablePipe()
        val (consumer, destination) = ParcelFileDescriptor.createReliablePipe()
        val resolver = ContentResolver.wrap(provider { mode ->
            when (mode) {
                "r" -> source
                "w" -> destination
                else -> error("Unexpected mode")
            }
        })
        val feed = launch(Dispatchers.IO) {
            ParcelFileDescriptor.AutoCloseOutputStream(producer).use { it.write(input.readBytes()) }
        }
        val bytes = async(Dispatchers.IO) {
            ParcelFileDescriptor.AutoCloseInputStream(consumer).use { it.readBytes() }
        }
        try {
            withTimeout(15_000) {
                assertTrue(recoverDocument(resolver, dir, Uri.parse("content://perch.test/backup"), key) {
                    Uri.parse("content://perch.test/restored")
                })
                feed.join()
                assertArrayEquals(original, bytes.await())
            }
        } finally {
            source.close()
            destination.close()
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun cancelledRecoveryStopsWaitingForStalledProvider() = runBlocking {
        val (reader, writer) = ParcelFileDescriptor.createReliablePipe()
        val opened = CompletableDeferred<Unit>()
        val resolver = ContentResolver.wrap(provider { mode ->
            check(mode == "r")
            opened.complete(Unit)
            reader
        })
        val recovery = launch {
            recoverDocument(resolver, dir, Uri.parse("content://perch.test/stalled"), key) {
                error("Incomplete input should not reach the save picker")
            }
        }
        try {
            withTimeout(5_000) { opened.await() }
            delay(250)
            assertTrue(recovery.isActive)
            withTimeout(3_000) { recovery.cancelAndJoin() }
            assertTrue(reader.fileDescriptor?.valid() != true)
        } finally {
            writer.close()
            reader.close()
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun providerReceivesAFailureWhenPipeWriteIsInterrupted() {
        val (reader, writer) = ParcelFileDescriptor.createReliablePipe()
        val destination = Uri.parse("content://perch.test/clip")
        reader.use {
            writer.use {
                val resolver = ContentResolver.wrap(provider { mode ->
                    check(mode == "w")
                    writer
                })
                requireNotNull(resolver.openFileDescriptor(destination, "w")).use { fd ->
                    val failed = runCatching {
                        writeRecovered(fd) { output ->
                            output.write(42)
                            throw IOException("source stopped")
                        }
                    }
                    assertEquals("source stopped", failed.exceptionOrNull()?.message)
                }
                val error = runCatching { reader.checkError() }.exceptionOrNull()
                assertTrue("Provider should see the failed write", error is IOException)
            }
        }
    }

    @Test fun failedAndCancelledWritesRollBackAnEmptyLocalFile() {
        for (reason in listOf(IOException("test failure"), CancellationException("cancelled"))) {
            val failure = runCatching {
                ParcelFileDescriptor.open(result,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use { fd ->
                    writeRecovered(fd) { out ->
                        out.write(original)
                        assertEquals(original.size.toLong(), result.length())
                        throw reason
                    }
                }
            }
            assertSame(reason, failure.exceptionOrNull())
            assertTrue(result.exists())
            assertEquals(0L, result.length())
        }
    }
}

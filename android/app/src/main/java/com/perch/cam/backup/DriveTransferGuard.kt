package com.perch.cam.backup

import com.google.api.client.googleapis.media.MediaHttpUploader
import com.google.api.client.http.InputStreamContent
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import kotlin.coroutines.CoroutineContext

/** Own the stream even when a progress callback interrupts the resumable upload. */
internal fun <T> withUploadContent(
    input: InputStream,
    mime: String,
    length: Long,
    upload: (InputStreamContent) -> T
): T = input.use {
    val content = InputStreamContent(mime, it).setLength(length)
    content.setCloseInputStream(false)
    upload(content)
}

internal class StaleDriveTransferException : IllegalStateException("Drive backup settings changed.")

/** Drive invokes progress callbacks synchronously, outside a suspending function. */
internal class DriveTransferGuard(
    private val context: CoroutineContext,
    private val current: () -> Boolean
) {
    fun checkpoint() {
        context.ensureActive()
        val valid = current()
        context.ensureActive()
        if (!valid) throw StaleDriveTransferException()
    }

    fun watch(uploader: MediaHttpUploader) {
        uploader.setProgressListener { progress ->
            // Let the caller verify the final response before deciding whether to report success.
            if (progress.uploadState != MediaHttpUploader.UploadState.MEDIA_COMPLETE) checkpoint()
        }
    }
}

package com.perch.cam.backup

import com.google.api.client.googleapis.json.GoogleJsonError
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.HttpHeaders
import com.google.api.client.http.HttpResponseException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class DriveFailureTest {
    private val privateText = "person@example.invalid /private/camera.mp4 folder-id-123"

    private fun response(status: Int, reason: String): GoogleJsonResponseException {
        val details = GoogleJsonError().apply {
            message = privateText
            errors = listOf(GoogleJsonError.ErrorInfo().apply { this.reason = reason })
        }
        val builder = HttpResponseException.Builder(status, privateText, HttpHeaders())
            .setContent(privateText)
        return GoogleJsonResponseException(builder, details)
    }

    @Test fun apiFailuresDiscardStatusTextBodyMessageAndReason() {
        assertEquals(
            DriveResult.Failed("Google Drive could not complete the request. Try again later."),
            classifyDriveFailure(response(503, privateText))
        )
        assertEquals(
            DriveResult.Failed("Drive refused the request. Try again later or check Drive access."),
            classifyDriveFailure(response(403, "rateLimitExceeded"))
        )
    }

    @Test fun onlyUnauthorizedAndStorageQuotaResponsesStopNormalRetries() {
        assertEquals(DriveResult.AuthRequired(null), classifyDriveFailure(response(401, privateText)))
        assertEquals(DriveResult.QuotaExceeded(), classifyDriveFailure(response(403, "storageQuotaExceeded")))
        assertEquals(
            DriveResult.Failed("Google Drive could not complete the request. Try again later."),
            classifyDriveFailure(response(429, "storageQuotaExceeded"))
        )
    }

    @Test fun localFailuresDiscardExceptionAndCauseText() {
        assertEquals(
            DriveResult.Failed("Check your internet connection and phone storage, then try again."),
            classifyDriveFailure(IOException(privateText, IllegalArgumentException(privateText)))
        )
        assertEquals(
            DriveResult.Failed("Drive backup could not finish. Check backup settings and try again."),
            classifyDriveFailure(IllegalStateException(privateText))
        )
    }

    @Test fun knownProblemsKeepSpecificGuidance() {
        assertEquals(
            DriveResult.Failed("Cannot unlock Drive protection. Restore the recovery code in Settings."),
            classifyDriveFailure(DriveProblem.Protection())
        )
        assertEquals(
            DriveResult.Failed("Drive backup settings changed."),
            classifyDriveFailure(StaleDriveTransferException())
        )
    }

    @Test fun cancellationStillPropagates() {
        val cancellation = CancellationException(privateText)
        assertSame(cancellation, assertThrows(CancellationException::class.java) {
            classifyDriveFailure(cancellation)
        })
    }
}

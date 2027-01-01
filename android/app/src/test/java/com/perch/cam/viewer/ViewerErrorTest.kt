package com.perch.cam.viewer

import kotlinx.coroutines.CancellationException
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ViewerErrorTest {
    private val detail = "synthetic-private-name http://camera.invalid/?code=synthetic-private-code"
    private val payload = """{"error":"The camera is starting. Try again in a moment. $detail"}"""
    private var camera = PairedCamera("cam", "Door", 8080, "test-code", listOf("camera.invalid"))
    private val client = CameraClient { camera }

    private fun response(code: Int, path: String = "/") = Response.Builder()
        .request(Request.Builder().url("http://camera.invalid$path").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(detail)
        .body(payload.toResponseBody())
        .build()

    @Test fun okHttpLeavesErrorBodyUnreadAndKeepsStatus() {
        for (code in listOf(302, 400, 403, 404, 409, 503, 599)) response(code).use { result ->
            val error = assertThrows(CameraHttpException::class.java) {
                client.failOnError(result, "camera.invalid")
            }
            assertEquals(code, error.status)
            if (code == 409) assertEquals("Check that the camera is ready and supports this action.", viewerErrorMessage(error))
            assertFalse(viewerErrorMessage(error).contains("synthetic-private"))
            assertEquals(viewerErrorMessage(error), error.message)
            assertEquals(payload, result.body!!.string())
        }
    }

    @Test fun ownerRefusalOutlivesLateSuccessAndNetworkErrors() {
        for (path in listOf("/api/settings", "/api/messages", "/api/family", "/api/family/code", "/api/recordings")) {
            for (code in listOf(401, 403, 500)) {
                val before = client.ownerRevision.value
                val error = assertThrows(CameraHttpException::class.java) {
                    response(code, path).use { client.failOnError(it, "camera.invalid") }
                }
                assertEquals(code != 500, error.deniesAccess)
                response(200, path).use { client.failOnError(it, "camera.invalid") }
                assertEquals(before + (if (code == 500) 0L else 1L), client.ownerRevision.value)
            }
        }
    }

    @Test fun rateLimitOnlyMeansRefusalForTheSamePreviouslyRefusedCode() {
        fun failure(code: Int) = assertThrows(CameraHttpException::class.java) {
            response(code).use { client.failOnError(it, "camera.invalid") }
        }
        assertEquals(429, failure(429).status)
        assertEquals(401, failure(401).status)
        assertEquals(401, failure(429).status)
        camera = camera.copy(token = "replacement-test-code")
        assertEquals(429, failure(429).status)
        assertEquals(401, failure(401).status)
        response(204).use { client.failOnError(it, "camera.invalid") }
        assertEquals(429, failure(429).status)
    }

    @Test fun networkErrorsDoNotRevealDetailsOrAssumeTheCommandFailed() {
        for (error in listOf(SocketTimeoutException(detail), UnknownHostException(detail), IOException(detail))) {
            assertEquals("Check the camera and your connection before trying again.", viewerErrorMessage(error))
        }
        assertEquals("Check the camera before trying again.", viewerErrorMessage(IllegalArgumentException(detail)))
    }

    @Test fun cancellationPropagates() {
        val cancelled = CancellationException(detail)
        assertSame(cancelled, assertThrows(CancellationException::class.java) { viewerErrorMessage(cancelled) })
    }
}

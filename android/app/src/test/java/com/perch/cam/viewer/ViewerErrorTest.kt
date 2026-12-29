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
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

class ViewerErrorTest {
    private val detail = "synthetic-private-name http://camera.invalid/?code=synthetic-private-code"
    private val payload = """{"error":"The camera is starting. Try again in a moment. $detail"}"""
    private var camera = PairedCamera("cam", "Door", 8080, "test-code", listOf("camera.invalid"))
    private val client = CameraClient { camera }

    @Test fun okHttpLeavesErrorBodyUnreadAndKeepsStatus() {
        val response = Response.Builder()
            .request(Request.Builder().url("http://camera.invalid/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(409)
            .message(detail)
            .body(payload.toResponseBody())
            .build()
        response.use {
            val error = assertThrows(CameraHttpException::class.java) {
                client.failOnError(response, "camera.invalid")
            }
            assertEquals(409, error.status)
            assertEquals("Check that the camera is ready and supports this action.", viewerErrorMessage(error))
            assertEquals(viewerErrorMessage(error), error.message)
            assertEquals(payload, response.body!!.string())
        }
    }

    private fun connection(code: Int) = object : HttpURLConnection(URL("http://camera.invalid/")) {
        var requestedBody = false
        override fun getResponseCode() = code
        override fun getErrorStream() = payload.byteInputStream().also { requestedBody = true }
        override fun connect() = error("No network in this test")
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    @Test fun urlConnectionIgnoresPrivateBodyAndKeepsNonSuccessStatus() {
        for (code in listOf(302, 400, 403, 404, 503, 599)) {
            val conn = connection(code)
            val error = assertThrows(CameraHttpException::class.java) { client.failOnError(conn) }
            assertEquals(code, error.status)
            assertFalse(conn.requestedBody)
            assertFalse(viewerErrorMessage(error).contains("synthetic-private"))
            assertEquals(viewerErrorMessage(error), error.message)
        }
    }

    @Test fun rateLimitOnlyMeansRefusalForTheSamePreviouslyRefusedCode() {
        fun failure(code: Int) = assertThrows(CameraHttpException::class.java) {
            client.failOnError(connection(code))
        }
        assertEquals(429, failure(429).status)
        assertEquals(401, failure(401).status)
        assertEquals(401, failure(429).status)
        camera = camera.copy(token = "replacement-test-code")
        assertEquals(429, failure(429).status)
        assertEquals(401, failure(401).status)
        client.failOnError(connection(204))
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

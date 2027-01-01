package com.perch.cam.streaming

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class StreamFailureDetailTest {
    private val privateUrl = "https://example.invalid/private-camera?key=private-url"

    @Test
    fun malformedUrlStaysOutOfTheExceptionAndPublisherDetail() {
        val failure = runCatching { WhipClient.parseHttpUrl("invalid $privateUrl") }
            .exceptionOrNull() as WhipClient.WhipException
        assertEquals("Invalid stream URL", failure.message)
        assertEquals("Check the stream URL. Use http:// or https://.", streamFailureDetail(failure))
    }

    @Test
    fun publisherUsesOnlyTheFailureTypeAndHttpCode() {
        val message = "$privateUrl private response body"
        assertEquals(
            "HTTP 403. Check the stream credentials and publish permissions.",
            streamFailureDetail(WhipClient.WhipException(message, 403))
        )
        assertEquals(
            "Empty WHIP answer. Check the media server.",
            streamFailureDetail(WhipClient.WhipException(message, 201))
        )
        assertEquals(
            "Stream timed out. Check the network and server.",
            streamFailureDetail(SocketTimeoutException(message))
        )
        assertEquals(
            "Stream connection failed. Check the network and WHIP server.",
            streamFailureDetail(IOException(message))
        )
        assertEquals("Stream failed. Check the stream settings.", streamFailureDetail(IllegalStateException(message)))
    }

    @Test
    fun webRtcFailuresHaveDistinctFixedDetails() {
        val expected = mapOf(
            WebRtcFailure.PEER_CREATION_FAILED to "Cannot create a WebRTC connection. Restart the camera app.",
            WebRtcFailure.MISSING_LOCAL_SDP to "WebRTC has no local session description. Restart the camera app.",
            WebRtcFailure.PEER_FAILED to "WebRTC connection failed. Check the network and media server.",
            WebRtcFailure.PEER_CLOSED to "WebRTC connection closed. Check the media server.",
            WebRtcFailure.PEER_LOST to "WebRTC connection lost. Check the network."
        )
        for (failure in WebRtcFailure.values()) {
            assertEquals(failure.name, expected.getValue(failure), streamFailureDetail(WebRtcSessionException(failure)))
        }
    }

    @Test
    fun rawTextCannotSelectAWebRtcFailure() {
        for (text in listOf("peer connection FAILED", "peer connection CLOSED", "peer connection lost", "No local SDP")) {
            assertEquals(
                "Stream connection failed. Check the network and WHIP server.",
                streamFailureDetail(IOException(text))
            )
        }
    }

    @Test
    fun cancellationEscapesWithoutARetryReason() {
        val cancelled = CancellationException(privateUrl)
        assertSame(cancelled, runCatching { streamFailureDetail(cancelled) }.exceptionOrNull())
    }
}

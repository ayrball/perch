package com.perch.cam.streaming

import android.Manifest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Listening and talking over a real connection. The emulator's microphone gives silence, but it is sent all the same. */
@RunWith(AndroidJUnit4::class)
class LiveSoundLoopbackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    @Volatile private var micAllowed = true
    private val server = WhepServer(context, micAllowed = { micAllowed })

    @Before
    fun allowMicrophone() = instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)

    @After
    fun tearDown() = runBlocking { server.release() }

    private inner class Caller {
        private val gathered = CompletableDeferred<Unit>()
        val pc: PeerConnection = PeerFactory.get(context).createPeerConnection(
            PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN },
            object : PeerObserverAdapter() {
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
                }
            }
        )!!

        suspend fun call(): WhepAnswer {
            pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV))
            pc.setLocalDescriptionSuspend(pc.createOfferSuspend())
            withTimeoutOrNull(3_000) { gathered.await() }
            return server.open(pc.localDescription!!.description)
                .also { pc.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.ANSWER, it.sdp)) }
        }

        /** Packets of sound that came in. */
        fun received(): Long {
            val done = CountDownLatch(1)
            var packets = 0L
            pc.getStats { report ->
                packets = report.statsMap.values.filter { it.type == "inbound-rtp" }.sumOf { (it.members["packetsReceived"] as? Number)?.toLong() ?: 0L }
                done.countDown()
            }
            assertTrue("No WebRTC statistics arrived", done.await(2, TimeUnit.SECONDS))
            return packets
        }
    }

    @Test
    fun aViewerHearsTheCameraAndHangsUp() = runBlocking {
        val caller = Caller()
        val answer = caller.call()
        assertTrue(answer.sdp, "a=sendrecv" in answer.sdp)
        assertEquals(1, server.callCount.value)
        assertEquals("somebody who listens is not a second person watching", 0, server.viewerCount.value)
        val end = System.currentTimeMillis() + 20_000
        while (caller.received() < 10) {
            if (System.currentTimeMillis() > end) fail("no sound arrived")
            Thread.sleep(100)
        }
        assertTrue(server.close(answer.sessionId))
        assertEquals(0, server.callCount.value)
        caller.pc.dispose()
    }

    @Test
    fun releasingServerEndsActiveCallAndClearsMicrophone() = runBlocking {
        // Inspect ownership only. Never call native methods on a disposed track or source.
        fun resource(name: String) = WhepServer::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(server)

        val caller = Caller()
        try {
            val answer = caller.call()
            val end = System.currentTimeMillis() + 20_000
            while (caller.received() < 10) {
                if (System.currentTimeMillis() > end) fail("no sound arrived before release")
                Thread.sleep(100)
            }
            assertEquals(1, server.callCount.value)
            assertNotNull(resource("microphone"))
            assertNotNull(resource("microphoneSource"))

            server.release()

            assertEquals(0, server.callCount.value)
            assertFalse("session still open", server.close(answer.sessionId))
            assertNull(resource("microphone"))
            assertNull(resource("microphoneSource"))

            // Keep the caller connected and allow packets already in transit to arrive.
            Thread.sleep(500)
            val afterRelease = caller.received()
            Thread.sleep(1_000)
            assertEquals("audio continued after release", afterRelease, caller.received())
        } finally {
            caller.pc.dispose()
        }
    }

    @Test
    fun removingTheLastFamilyCodePreservesTheOwnersAudio() = runBlocking {
        val caller = Caller()
        try {
            val answer = caller.call()
            val end = System.currentTimeMillis() + 20_000
            while (caller.received() < 10) {
                if (System.currentTimeMillis() > end) fail("owner call did not start")
                Thread.sleep(100)
            }
            server.closeRevokedFamily(emptySet())
            assertEquals(1, server.callCount.value)
            val before = caller.received()
            while (caller.received() < before + 10) {
                if (System.currentTimeMillis() > end) fail("owner call interrupted")
                Thread.sleep(100)
            }
            assertTrue(server.close(answer.sessionId))
        } finally {
            caller.pc.dispose()
        }
    }

    @Test
    fun withoutTheMicrophoneAViewerCanStillTalk() = runBlocking {
        micAllowed = false
        val caller = Caller()
        val answer = caller.call()
        assertTrue(answer.sdp, "a=recvonly" in answer.sdp)
        caller.pc.dispose()
    }

    @Test
    fun aThirdCallIsRefused() = runBlocking {
        val callers = List(2) { Caller().apply { call() } }
        val third = Caller()
        try {
            third.call()
            fail("the third call should be refused")
        } catch (_: TooManyViewersException) {
        }
        (callers + third).forEach { it.pc.dispose() }
    }
}

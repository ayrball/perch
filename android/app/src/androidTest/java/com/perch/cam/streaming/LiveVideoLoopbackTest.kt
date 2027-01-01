package com.perch.cam.streaming

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The proof that matters: a viewer's own peer connection decodes real frames from the camera side. */
@RunWith(AndroidJUnit4::class)
class LiveVideoLoopbackTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val server = WhepServer(context, maxViewers = 2)
    @Volatile private var feeding = true

    private inner class TestViewer {
        val frames = AtomicInteger()
        @Volatile var size = 0 to 0
        @Volatile var luma = -1
        private val gathered = CompletableDeferred<Unit>()
        val pc: PeerConnection = PeerFactory.get(context).createPeerConnection(
            PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN },
            object : PeerObserverAdapter() {
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
                }
            }
        )!!

        suspend fun offer(videoOnly: Boolean = false): String {
            val t = pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            )
            // Browsers ask for sound too; the camera must cope with that section.
            if (!videoOnly) pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            )
            (t.receiver.track() as VideoTrack).addSink { f ->
                size = f.rotatedWidth to f.rotatedHeight
                f.buffer.toI420()!!.let { luma = it.dataY.get(0).toInt() and 0xFF; it.release() }
                frames.incrementAndGet()
            }
            pc.setLocalDescriptionSuspend(pc.createOfferSuspend())
            withTimeoutOrNull(3_000) { gathered.await() }
            return pc.localDescription!!.description
        }

        suspend fun accept(answer: String) = pc.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.ANSWER, answer))
    }

    private fun feedGrayFrames() = thread {
        while (feeding) {
            val b = JavaI420Buffer.allocate(640, 360)
            for (i in 0 until b.dataY.capacity()) b.dataY.put(i, 160.toByte())
            for (i in 0 until b.dataU.capacity()) b.dataU.put(i, 128.toByte())
            for (i in 0 until b.dataV.capacity()) b.dataV.put(i, 128.toByte())
            server.push(VideoFrame(b, 0, System.nanoTime()))
            Thread.sleep(40)
        }
    }

    private fun waitFor(ms: Long, what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!done()) {
            if (System.currentTimeMillis() > end) fail("Timed out waiting for $what")
            Thread.sleep(50)
        }
    }

    @After
    fun tearDown() = runBlocking { feeding = false; Thread.sleep(100); server.release() }

    @Test
    fun aViewerReceivesDecodedFrames() = runBlocking {
        feedGrayFrames()
        val viewer = TestViewer()
        val answer = server.open(viewer.offer())
        viewer.accept(answer.sdp)
        waitFor(20_000, "decoded frames") { viewer.frames.get() >= 10 }
        assertEquals(16f / 9f, viewer.size.first.toFloat() / viewer.size.second, 0.05f)
        assertTrue("brightness ${viewer.luma}", viewer.luma in 140..180)
        assertEquals(1, server.viewerCount.value)
        assertTrue(server.close(answer.sessionId))
        assertFalse(server.close(answer.sessionId))
        viewer.pc.dispose()
    }

    @Test
    fun revokingOneFamilyViewerKeepsTheOtherPictureMoving() = runBlocking {
        feedGrayFrames()
        val removed = TestViewer()
        val kept = TestViewer()
        try {
            val first = server.open(removed.offer(videoOnly = true), familyToken = "one")
            removed.accept(first.sdp)
            val second = server.open(kept.offer(videoOnly = true), familyToken = "two")
            kept.accept(second.sdp)
            waitFor(20_000, "both family pictures") { removed.frames.get() >= 5 && kept.frames.get() >= 5 }
            server.closeRevokedFamily(setOf("one", "two", "three"))
            assertEquals(2, server.viewerCount.value)
            server.closeRevokedFamily(setOf("two"))
            assertEquals(1, server.viewerCount.value)
            assertFalse(server.close(first.sessionId))
            val before = kept.frames.get()
            waitFor(10_000, "remaining family picture") { kept.frames.get() >= before + 10 }
            assertTrue(server.close(second.sessionId))
        } finally {
            removed.pc.dispose()
            kept.pc.dispose()
        }
    }

    @Test
    fun twoViewersWatchAtOnceAndAThirdIsRefused() = runBlocking {
        feedGrayFrames()
        val viewers = List(2) { TestViewer() }
        viewers.forEach { it.accept(server.open(it.offer()).sdp) }
        viewers.forEach { v -> waitFor(20_000, "decoded frames") { v.frames.get() >= 5 } }
        val third = TestViewer()
        try {
            server.open(third.offer())
            fail("the third viewer should be refused")
        } catch (_: TooManyViewersException) {
        }
        (viewers + third).forEach { it.pc.dispose() }
        waitFor(30_000, "abandoned viewers to be dropped") { server.viewerCount.value == 0 }
    }

    @Test
    fun aBadOfferFreesItsSlot() = runBlocking {
        try {
            server.open("v=0\r\nnonsense")
            fail("nonsense should be refused")
        } catch (_: BadOfferException) {
        }
        assertEquals(0, server.viewerCount.value)
    }
}

package com.perch.cam.viewer

import com.perch.cam.ui.MessageListState
import com.perch.cam.ui.VoiceDraft
import com.perch.cam.util.MiniJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

class MessagePostInstrumentedTest {
    @Test fun eachSaveSendsOnlyOneRequestEvenAfterLostOrRetryableReplies() = runBlocking {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val client = CameraClient {
                PairedCamera("cam-1", "Door", server.localPort, "test", listOf("127.0.0.1"))
            }
            val peer = launch(Dispatchers.IO) {
                for (step in 0..4) server.accept().use connection@{ socket ->
                    socket.soTimeout = 10000
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val path = if (step == 0) "GET /api/status" else "POST /api/messages"
                    assertTrue(reader.readLine().startsWith("$path "))
                    val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    assertEquals("Bearer test", headers["authorization"])
                    if (step != 0) {
                        val size = headers.getValue("content-length").toInt()
                        val raw = ByteArray(size) {
                            reader.read().also { assertTrue(it >= 0) }.toByte()
                        }
                        val body = MiniJson.parseObject(raw.decodeToString())!!
                        if (step <= 2) {
                            assertEquals("Voice $step", body["name"])
                            assertEquals("AQID", body["audio"])
                        } else {
                            assertEquals("Entr\u00e9e $step", body["text"])
                        }
                    }
                    if (step == 1) return@connection // Lost response after receiving the whole recording.
                    val status = when (step) {
                        2 -> "503 Service Unavailable\r\nRetry-After: 0"
                        4 -> "201 Created"
                        else -> "200 OK"
                    }
                    val data = if (step == 0) """{"cameraId":"cam-1","timestamp":123456}""" else "{}"
                    val response = "HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: ${data.length}\r\n\r\n$data"
                    socket.getOutputStream().write(response.toByteArray())
                }
            }
            val audio = byteArrayOf(1, 2, 3)
            val draft = VoiceDraft(audio, 1)
            val list = MessageListState { error("Unexpected list request") }
            fun unexpected(message: String): Unit = error("Unexpected confirmation: $message")
            draft.name = "Voice 1"
            draft.save(draft.editor!!, list, false, ::unexpected, client::addVoiceMessage)
            assertTrue(draft.uncertain)
            draft.hide(draft.editor!!)
            draft.reopen()
            assertEquals("Voice 1", draft.name)
            draft.save(draft.editor!!, list, false, ::unexpected, client::addVoiceMessage)
            draft.name = "Voice 2"
            draft.save(draft.editor!!, list, true, ::unexpected, client::addVoiceMessage)
            assertTrue(draft.uncertain)
            assertArrayEquals(audio, draft.audio)
            val unexpected = runCatching { client.addTextMessage("Entr\u00e9e 3") }.exceptionOrNull()
            assertTrue(unexpected is IOException)
            client.addTextMessage("Entr\u00e9e 4")
            peer.join()
        }
    }
}

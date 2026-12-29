package com.perch.cam.control

import com.perch.cam.voice.MessageStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL

class MessageStorageHttpTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun damagedIndexNeverProducesAFalseConfirmationOrExposesContents() {
        val store = MessageStore(folder.root)
        val backend = object : ControlBackend by FakeBackend() {
            override fun messages() = store.checkedMessages()
            override fun addTextMessage(text: String) = store.addText(text)
            override fun removeMessage(id: String) = store.remove(id)
        }
        val port = ServerSocket(0).use { it.localPort }
        val server = ControlServer(ControlApi(backend) { "owner-test" }, port)
        fun change(method: String, path: String = ""): Pair<Int, String> {
            val conn = URL("http://127.0.0.1:$port/api/messages$path").openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.requestMethod = method
                conn.setRequestProperty("Authorization", "Bearer owner-test")
                if (method == "POST") {
                    conn.doOutput = true
                    conn.outputStream.use { it.write("""{"text":"Next"}""".toByteArray()) }
                }
                val code = conn.responseCode
                val stream = if (code >= 400) conn.errorStream else conn.inputStream
                return code to stream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
        val original = store.addText("Private test message")!!
        val index = folder.root.resolve("messages.json")
        val good = index.readText()
        val damaged = good.dropLast(1)
        index.writeText(damaged)
        assertTrue(server.start())
        try {
            val refused = 500 to """{"error":"Internal error"}"""
            assertEquals(refused, change("GET"))
            assertEquals(refused, change("POST", "/hello/play"))
            assertEquals(refused, change("POST"))
            assertEquals(refused, change("DELETE", "/hello"))
            assertEquals(damaged, index.readText())
            index.writeText(good)
            assertEquals(201, change("POST").first)
            assertEquals(original, MessageStore(folder.root).find(original.id))
        } finally {
            server.stop()
        }
    }
}

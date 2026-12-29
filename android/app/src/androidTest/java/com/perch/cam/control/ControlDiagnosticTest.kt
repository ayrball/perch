package com.perch.cam.control

import com.perch.cam.DiagnosticWindow
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ControlDiagnosticTest {
    @Test fun handlerFailureKeepsPathAndExceptionOutOfResponseAndLog() {
        val marker = UUID.randomUUID().toString()
        val path = "path-$marker"
        val detail = "detail-$marker"
        val token = "token-$marker"
        val backend = Proxy.newProxyInstance(
            ControlBackend::class.java.classLoader, arrayOf(ControlBackend::class.java)
        ) { _, method, args ->
            assertEquals("messageAudio", method.name)
            assertEquals(path, args!![0])
            throw IllegalStateException(detail)
        } as ControlBackend
        val port = ServerSocket(0).use { it.localPort }
        val server = ControlServer(ControlApi(backend) { token }, port)
        val logs = DiagnosticWindow()
        assertTrue(server.start())
        try {
            val conn = URL("http://127.0.0.1:$port/api/messages/$path/audio").openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.setRequestProperty("Authorization", "Bearer $token")
                assertEquals(500, conn.responseCode)
                val body = conn.errorStream.bufferedReader().use { it.readText() }
                assertEquals("""{"error":"Internal error"}""", body)
            } finally {
                conn.disconnect()
            }
        } finally {
            server.stop()
        }
        logs.assertPrivate("Control API handler failed", path, detail, token)
    }
}

package com.perch.cam

import android.os.Process
import android.util.Log
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.UUID

/** Check only our test process. Never print Android logs or clear the device buffer. */
internal class DiagnosticWindow {
    private val marker = UUID.randomUUID()
    init { Log.i("PerchTest", "start-$marker") }

    fun assertPrivate(expected: String, vararg forbidden: String) {
        Log.i("PerchTest", "end-$marker")
        val reader = ProcessBuilder("logcat", "-d", "-v", "raw", "--pid=${Process.myPid()}").start()
        var started = false
        var ended = false
        var found = false
        var leaked = false
        reader.inputStream.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line.contains("start-$marker")) started = true
                if (!started || ended) continue
                if (line.contains("end-$marker")) ended = true
                if (line.contains(expected)) found = true
                if (forbidden.any { line.contains(it) }) leaked = true
            }
        }
        assertEquals(0, reader.waitFor())
        assertTrue("Missing test log markers", started && ended)
        assertTrue("Expected failure log missing", found)
        assertFalse("Private test data in logs", leaked)
    }
}

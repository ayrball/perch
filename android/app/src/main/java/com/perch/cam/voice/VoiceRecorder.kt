package com.perch.cam.voice

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import java.io.File

/** Records speech into a small file. The caller holds the microphone permission. */
class VoiceRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var startedAt = 0L

    /** The loudest moment so far, 0..32767. */
    var loudest = 0
        private set

    val seconds: Int get() = if (recorder == null) 0 else ((System.nanoTime() - startedAt) / 1_000_000_000L).toInt()

    fun start(file: File): Boolean {
        stop()
        file.parentFile?.mkdirs()
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
        return try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(32_000)
            r.setAudioEncodingBitRate(48_000)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            loudest = 0
            startedAt = System.nanoTime()
            true
        } catch (e: Exception) {
            Log.w("Perch:VoiceRecorder", "The microphone could not be used", e)
            r.release()
            file.delete()
            false
        }
    }

    fun measure() {
        loudest = maxOf(loudest, runCatching { recorder?.maxAmplitude }.getOrNull() ?: 0)
    }

    /** False when there is nothing usable in the file. */
    fun stop(): Boolean {
        val r = recorder ?: return false
        recorder = null
        return try {
            r.stop()
            true
        } catch (e: RuntimeException) { // stopped before it had recorded anything
            false
        } finally {
            r.release()
        }
    }
}

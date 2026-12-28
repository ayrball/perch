package com.perch.cam.detection

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.*

internal class SoundGate {
    private val last = mutableMapOf<String, Long>()
    fun accept(label: String, score: Float, now: Long): String? {
        if (score !in 0.55f..1f) return null
        val event = when (label) {
            "Bark", "Bow-wow" -> "Possible barking"
            "Shatter", "Breaking" -> "Possible breaking sound"
            "Smoke detector, smoke alarm", "Fire alarm", "Alarm", "Car alarm" -> "Possible alarm"
            else -> return null
        }
        if (now - (last[event] ?: -60_000L) < 60_000L) return null
        last[event] = now
        return event
    }
}

/** Use a separate LiteRT interpreter. The two MediaPipe tasks share a native graph registry. */
internal class SoundModel(context: Context) : AutoCloseable {
    private val labels = context.assets.open("yamnet_labels.txt").bufferedReader().use { it.readLines() }
    private val bytes = context.assets.open("yamnet.tflite").use { it.readBytes() }
    private val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply {
        put(bytes)
        rewind()
    }
    // Use the CPU kernels directly. The optimized delegate crashed on cold x86_64 starts.
    private val interpreter = Interpreter(buffer, Interpreter.Options().setNumThreads(1).setUseXNNPACK(false))
    val sampleCount = interpreter.getInputTensor(0).numElements()
    private val input = ByteBuffer.allocateDirect(sampleCount * 4).order(ByteOrder.nativeOrder())
    private val output = ByteBuffer.allocateDirect(interpreter.getOutputTensor(0).numBytes()).order(ByteOrder.nativeOrder())
    fun classify(chunk: ShortArray): Map<String, Float> {
        require(chunk.size == sampleCount)
        input.rewind()
        for (sample in chunk) input.putFloat(sample / 32768f)
        input.rewind()
        output.rewind()
        interpreter.run(input, output)
        output.rewind()
        return labels.associateWith { output.float }
    }
    override fun close() = interpreter.close()
}

internal class SoundMonitor(private val context: Context) {
    private val options = context.getSharedPreferences("sound_options", Context.MODE_PRIVATE)
    private val gate = SoundGate()

    @SuppressLint("MissingPermission")
    suspend fun run(available: () -> Boolean, alert: (String) -> Unit) {
        fun enabled() = options.getBoolean("enabled", false) && available()
        while (currentCoroutineContext().isActive) {
            delay(2_000)
            if (!enabled()) continue
            try {
                val model = SoundModel(context)
                try {
                    if (!enabled()) continue
                    val mic = AudioRecord(MediaRecorder.AudioSource.MIC, 16_000, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, maxOf(64_000, AudioRecord.getMinBufferSize(
                            16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)))
                    try {
                        val chunk = ShortArray(model.sampleCount)
                        mic.startRecording()
                        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                        var used = 0
                        while (currentCoroutineContext().isActive && enabled()) {
                            val read = mic.read(chunk, used, minOf(1_600, chunk.size - used))
                            check(read > 0)
                            used += read
                            if (used < chunk.size) continue
                            used = 0
                            for ((label, score) in model.classify(chunk)) {
                                val event = gate.accept(label, score, SystemClock.elapsedRealtime())
                                if (event != null && enabled()) alert(event)
                            }
                        }
                    } finally { mic.release() }
                } finally { model.close() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                Log.w("Perch:Sound", "Sound model unavailable", e)
                return
            } catch (e: Exception) {
                Log.w("Perch:Sound", "Sound detection paused", e)
                delay(30_000)
            }
        }
    }
}

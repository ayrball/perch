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

internal enum class SoundTarget { CLIP, GAP, STALE }

internal class SoundGate {
    // Both maps have at most three entries, one per recognized sound category.
    private val lastRecorded = mutableMapOf<String, Long>()
    private val lastWithoutClip = mutableMapOf<String, Long>()

    fun accept(label: String, score: Float, now: Long, target: (() -> SoundTarget)?): String? {
        if (score !in 0.55f..1f) return null
        val event = when (label) {
            "Bark", "Bow-wow" -> "Possible barking"
            "Shatter", "Breaking" -> "Possible breaking sound"
            "Smoke detector, smoke alarm", "Fire alarm", "Alarm", "Car alarm" -> "Possible alarm"
            else -> return null
        }
        if (now - (lastRecorded[event] ?: -COOLDOWN_MS) < COOLDOWN_MS) return null
        // A gap alert must not suppress the first sound with footage. Only a successful
        // mark on an open file starts the recorded cooldown.
        when (target?.invoke()) {
            SoundTarget.CLIP -> lastRecorded[event] = now
            SoundTarget.GAP -> {
                if (now - (lastWithoutClip[event] ?: -COOLDOWN_MS) < COOLDOWN_MS) return null
                lastWithoutClip[event] = now
            }
            SoundTarget.STALE, null -> return null
        }
        return event
    }

    private companion object {
        const val COOLDOWN_MS = 60_000L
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
    suspend fun run(available: () -> Boolean, captureEventClip: () -> (() -> SoundTarget)?, alert: (String) -> Unit) {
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
                        if (!enabled()) continue
                        mic.startRecording()
                        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                        var used = 0
                        var target: (() -> SoundTarget)? = null
                        while (currentCoroutineContext().isActive && enabled()) {
                            if (used == 0) target = captureEventClip()
                            val read = mic.read(chunk, used, minOf(1_600, chunk.size - used))
                            check(read > 0)
                            used += read
                            if (used < chunk.size) continue
                            used = 0
                            if (!enabled()) break
                            if (target == null) continue
                            val scores = model.classify(chunk)
                            if (!currentCoroutineContext().isActive || !enabled()) break
                            for ((label, score) in scores) {
                                val event = gate.accept(label, score, SystemClock.elapsedRealtime(), target)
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

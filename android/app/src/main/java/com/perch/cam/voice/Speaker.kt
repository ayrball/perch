package com.perch.cam.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt

/** Turns the phone's volume up while Perch has something to say, and back afterwards. */
class SpeakerVolume(context: Context, private val percent: () -> Int) {
    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var users = 0
    private var before = 0

    @Synchronized
    fun raise() {
        if (users++ > 0) return
        before = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        set((max * percent() / 100f).roundToInt().coerceIn(1, max))
    }

    @Synchronized
    fun lower() {
        if (users == 0 || --users > 0) return
        set(before)
    }

    @Synchronized
    fun reset() {
        if (users == 0) return
        users = 0
        set(before)
    }

    private fun set(volume: Int) {
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0) } // refused in Do Not Disturb
    }
}

/** Says one thing at a time through the phone's speaker, with Android's own voice. */
class Speaker(private val context: Context, private val volume: SpeakerVolume) {

    private val tag = "Perch:Speaker"
    private val oneAtATime = Mutex()
    private var tts: TextToSpeech? = null
    @Volatile private var done: CompletableDeferred<Boolean>? = null

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    /** Returns when it was said. False when it could not be said, or was stopped. */
    suspend fun say(text: String): Boolean = output { finished ->
        val engine = engine() ?: return@output false
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), UUID.randomUUID().toString())
        if (result == TextToSpeech.SUCCESS) finished.await() else false
    }

    suspend fun play(file: File): Boolean = output { finished ->
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(SPEECH)
            player.setOnCompletionListener { finished.complete(true) }
            player.setOnErrorListener { _, _, _ -> finished.complete(false) }
            withContext(Dispatchers.IO) {
                player.setDataSource(file.absolutePath)
                player.prepare()
            }
            player.start()
            finished.await()
        } catch (e: IOException) {
            Log.w(tag, "Could not play ${file.name}", e)
            false
        } finally {
            player.release()
        }
    }

    /** "Speak after the tone." */
    suspend fun tone(): Boolean = output {
        val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
        try {
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 400)
            delay(500)
            true
        } finally {
            tone.release()
        }
    }

    fun stop() {
        tts?.stop()
        done?.complete(false)
    }

    fun release() {
        stop()
        tts?.shutdown()
        tts = null
    }

    private suspend fun output(block: suspend (CompletableDeferred<Boolean>) -> Boolean): Boolean = oneAtATime.withLock {
        withContext(Dispatchers.Main) {
            val finished = CompletableDeferred<Boolean>()
            done = finished
            volume.raise()
            _speaking.value = true
            try {
                withTimeoutOrNull(LONGEST_MS) { block(finished) } ?: false
            } catch (e: RuntimeException) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(tag, "Could not speak", e)
                false
            } finally {
                tts?.stop()
                _speaking.value = false
                volume.lower()
                done = null
            }
        }
    }

    private suspend fun engine(): TextToSpeech? {
        tts?.let { return it }
        val ready = CompletableDeferred<Boolean>()
        val created = TextToSpeech(context.applicationContext) { ready.complete(it == TextToSpeech.SUCCESS) }
        if (withTimeoutOrNull(ENGINE_START_MS) { ready.await() } != true) {
            Log.w(tag, "This phone has no voice installed")
            created.shutdown()
            return null
        }
        created.setAudioAttributes(SPEECH)
        created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) { done?.complete(true) }
            @Deprecated("Android still asks for it")
            override fun onError(id: String?) { done?.complete(false) }
        })
        tts = created
        return created
    }

    private companion object {
        const val LONGEST_MS = 60_000L
        const val ENGINE_START_MS = 8_000L
        val SPEECH: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}

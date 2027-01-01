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

/** Only an explicit request made during this call may start while it is active. */
internal class Playback(private val requestedDuring: Long?, private val currentCall: () -> Long?) {
    val id = UUID.randomUUID().toString()
    val finished = CompletableDeferred<Boolean>()

    fun finishSpeech(utteranceId: String?, success: Boolean) {
        if (utteranceId == id) finished.complete(success)
    }

    fun allowed(): Boolean {
        val call = currentCall()
        return !finished.isCompleted && (call == null || call == requestedDuring)
    }

    fun interruptForCall(): Boolean = !allowed() && finished.complete(false)

    suspend fun start(launch: () -> Boolean): Boolean {
        if (!allowed() || !launch()) return false
        return finished.await()
    }
}

/** Says one thing at a time through the phone's speaker, with Android's own voice. */
class Speaker(
    private val context: Context,
    private val volume: SpeakerVolume,
    private val currentCall: () -> Long?
) {
    private var released = false

    private val tag = "Perch:Speaker"
    private val oneAtATime = Mutex()
    private val tts = SpeechEngine<TextToSpeech>(
        stopEngine = { it.stop() },
        shutdownEngine = { it.shutdown() },
        warn = { Log.w(tag, it) }
    )
    @Volatile private var active: Playback? = null

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    /** Returns when it was said. False when it could not be said, or was stopped. */
    suspend fun say(text: String, requestedDuring: Long? = null): Boolean = output(requestedDuring) { playback ->
        val engine = engine() ?: return@output false
        playback.start {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), playback.id) == TextToSpeech.SUCCESS
        }
    }

    suspend fun play(file: File, requestedDuring: Long? = null): Boolean = output(requestedDuring) { playback ->
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(SPEECH)
            player.setOnCompletionListener { playback.finished.complete(true) }
            player.setOnErrorListener { _, _, _ -> playback.finished.complete(false) }
            withContext(Dispatchers.IO) {
                player.setDataSource(file.absolutePath)
                player.prepare()
            }
            playback.start {
                player.start()
                true
            }
        } catch (e: IOException) {
            Log.w(tag, "Could not play audio")
            false
        } finally {
            player.release()
        }
    }

    /** "Speak after the tone." */
    suspend fun tone(): Boolean = output { playback ->
        val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
        try {
            if (!playback.allowed()) return@output false
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 400)
            withTimeoutOrNull(500L) { playback.finished.await() } ?: true
        } finally {
            tone.release()
        }
    }

    fun onCallStarted() {
        if (active?.interruptForCall() == true) tts.stop()
    }

    fun release() {
        released = true
        tts.release()
        active?.finished?.complete(false)
    }

    private suspend fun output(
        requestedDuring: Long? = null,
        block: suspend (Playback) -> Boolean
    ): Boolean = oneAtATime.withLock {
        withContext(Dispatchers.Main) {
            val playback = Playback(requestedDuring, currentCall)
            if (released || !playback.allowed()) return@withContext false
            val lower = volume.raise()
            active = playback
            _speaking.value = true
            try {
                withTimeoutOrNull(LONGEST_MS) { block(playback) } ?: false
            } catch (e: RuntimeException) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(tag, "Could not speak")
                false
            } finally {
                try {
                    tts.stop()
                } finally {
                    _speaking.value = false
                    active = null
                    lower()
                }
            }
        }
    }

    private suspend fun engine(): TextToSpeech? = tts.acquire(
        create = { ready ->
            TextToSpeech(context.applicationContext) { ready.complete(it == TextToSpeech.SUCCESS) }
        },
        configure = { created ->
            created.setAudioAttributes(SPEECH)
            created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) { active?.finishSpeech(id, true) }
                @Deprecated("Android still asks for it")
                override fun onError(id: String?) { active?.finishSpeech(id, false) }
            })
        }
    )

    private companion object {
        const val LONGEST_MS = 60_000L
        val SPEECH: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}

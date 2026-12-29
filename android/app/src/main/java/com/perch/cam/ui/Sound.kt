package com.perch.cam.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.TalkConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/** Live sound with the camera on screen. Off until somebody asks for it. */
class LiveSound {
    private var connection: TalkConnection? = null

    var isListening by mutableStateOf(false)
        private set
    var isTalking by mutableStateOf(false)
        private set
    var isConnected by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set

    fun listen(on: Boolean) {
        isListening = on
        connection?.setListening(on)
    }

    fun talk(on: Boolean) {
        isTalking = on
        connection?.setTalking(on)
    }

    internal suspend fun run(context: Context, link: CameraLink) {
        try {
            while (true) {
                try {
                    val talk = TalkConnection(context, link.client)
                    connection = talk
                    talk.setListening(isListening)
                    talk.setTalking(isTalking)
                    withContext(Dispatchers.Default) { talk.run { isConnected = true; problem = null } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    isConnected = false
                    problem = if (e is CameraHttpException && e.status == 503) "2 people are talking already" else "No sound yet. Perch keeps trying."
                }
                delay(2_000)
            }
        } finally {
            connection = null
            isConnected = false
            problem = null
        }
    }

    /** The screen went away: never leave a microphone open behind it. */
    internal fun hangUp() {
        isTalking = false
    }
}

@Composable
fun rememberLiveSound(link: CameraLink): LiveSound {
    val context = LocalContext.current
    val sound = remember(link) { LiveSound() }
    val wanted = sound.isListening || sound.isTalking
    // Stays connected for a moment, so talking again right after a pause starts at once.
    var open by remember(link) { mutableStateOf(false) }
    WhileVisible(link, wanted) {
        if (wanted) open = true else { delay(8_000); open = false }
    }
    WhileVisible(link, open) {
        if (open) try { sound.run(context, link) } finally { sound.hangUp() }
    }
    DisposableEffect(link) { onDispose { sound.hangUp() } }
    return sound
}

/** Borrow the recording. Closing the source must leave a draft available for saving. */
internal class VoiceMediaDataSource(audio: ByteArray) : MediaDataSource() {
    @Volatile private var bytes: ByteArray? = audio

    override fun getSize(): Long = bytes?.size?.toLong() ?: 0L

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        val data = bytes ?: return -1
        if (position < 0 || position >= data.size) return -1
        val start = position.toInt()
        val count = minOf(size, data.size - start)
        data.copyInto(buffer, offset, start, start + count)
        return count
    }

    override fun close() { bytes = null }
}

internal class VoicePlaybackException(cause: Exception) : Exception("The message can't be played now.", cause)

/** Main-thread only. Each play owns a child job, even when replaying the same key. */
class VoicePlayer {
    private var request: Job? = null
    private var player: MediaPlayer? = null
    private var source: VoiceMediaDataSource? = null

    var playing by mutableStateOf<String?>(null)
        private set

    /** Stay suspended through completion so cancellation also stops preparation and playback. */
    suspend fun play(key: String, load: suspend () -> ByteArray): Unit = coroutineScope {
        ensureActive()
        stop()
        val owner = coroutineContext.job
        request = owner
        playing = key
        try {
            val audio = load()
            owner.ensureActive()
            try {
                playAudio(owner, audio)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw VoicePlaybackException(e)
            }
        } catch (e: Exception) {
            // A cancelled network call can still finish with an IOException.
            owner.ensureActive()
            throw e
        } finally {
            if (request === owner) release()
        }
    }

    private suspend fun playAudio(owner: Job, audio: ByteArray) {
        val finished = CompletableDeferred<Exception?>()
        val media = MediaPlayer()
        player = media
        media.setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        media.setDataSource(VoiceMediaDataSource(audio).also { source = it })
        media.setOnPreparedListener {
            if (request === owner && owner.isActive && !finished.isCompleted) {
                try {
                    it.start()
                } catch (e: Exception) {
                    finished.complete(e)
                }
            }
        }
        media.setOnCompletionListener { finished.complete(null) }
        media.setOnErrorListener { _, what, extra ->
            finished.complete(IllegalStateException("MediaPlayer error $what ($extra)"))
            true
        }
        media.prepareAsync()
        finished.await()?.let { throw it }
    }

    fun stop() {
        val owner = request ?: return
        try {
            release()
        } finally {
            owner.cancel()
        }
    }

    private fun release() {
        request = null
        playing = null
        val media = player
        player = null
        try {
            media?.release()
        } finally {
            source?.close()
            source = null
        }
    }
}

@Composable
fun rememberVoicePlayer(vararg keys: Any?): VoicePlayer {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player = remember(lifecycle, *keys) { VoicePlayer() }
    DisposableEffect(lifecycle, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player.stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player.stop()
        }
    }
    return player
}

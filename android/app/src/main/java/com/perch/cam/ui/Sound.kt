package com.perch.cam.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.TalkConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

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

/** Plays a short recording that came from a camera. */
class VoicePlayer(private val context: Context) {
    private var player: MediaPlayer? = null

    /** What is playing now, as the caller named it. */
    var playing by mutableStateOf<String?>(null)
        private set

    suspend fun play(key: String, audio: ByteArray) {
        stop()
        val file = withContext(Dispatchers.IO) { File(context.cacheDir, "voice_playing.m4a").apply { writeBytes(audio) } }
        player = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            setDataSource(file.path)
            setOnCompletionListener { this@VoicePlayer.stop() }
            setOnErrorListener { _, _, _ -> this@VoicePlayer.stop(); true }
            prepare()
            start()
        }
        playing = key
    }

    fun stop() {
        player?.release()
        player = null
        playing = null
    }
}

@Composable
fun rememberVoicePlayer(): VoicePlayer {
    val context = LocalContext.current
    val player = remember { VoicePlayer(context) }
    DisposableEffect(player) { onDispose { player.stop() } }
    return player
}

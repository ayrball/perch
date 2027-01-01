package com.perch.cam.control

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import com.perch.cam.voice.MediaVolume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal interface AlarmPlayer {
    fun prepare(onError: () -> Unit)
    fun start()
    fun stop()
    fun release()
}

internal interface SirenQueue {
    fun post(task: Runnable, delayMs: Long = 0): Boolean
    fun cancel(task: Runnable)
}

private class AndroidAlarm(private val context: Context) : AlarmPlayer {
    private val player = MediaPlayer()

    override fun prepare(onError: () -> Unit) {
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: error("No alarm sound available")
        player.setOnErrorListener { _, _, _ -> onError(); true }
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        player.setDataSource(context, uri)
        player.isLooping = true
        player.prepare()
    }

    override fun start() = player.start()
    override fun stop() = player.stop()
    override fun release() = player.release()
}

class SirenPlayer internal constructor(
    private val queue: SirenQueue,
    private val volume: MediaVolume,
    private val create: () -> AlarmPlayer
) {
    constructor(context: Context) : this(object : SirenQueue {
        private val handler = Handler(Looper.getMainLooper())
        override fun post(task: Runnable, delayMs: Long) = handler.postDelayed(task, delayMs)
        override fun cancel(task: Runnable) = handler.removeCallbacks(task)
    }, object : MediaVolume {
        private val manager by lazy {
            context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        }
        override fun current() = manager.getStreamVolume(AudioManager.STREAM_ALARM)
        override fun maximum() = manager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        override fun set(level: Int) = manager.setStreamVolume(AudioManager.STREAM_ALARM, level, 0)
    }, { AndroidAlarm(context.applicationContext) })

    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    // Commands can come from any thread. Only the main thread touches audio and timers.
    private var latest = 0L
    private var closed = false
    private var player: AlarmPlayer? = null
    private var owner = 0L
    private var timeout: Runnable? = null
    private var restore: (() -> Unit)? = null

    @Synchronized
    fun start(seconds: Int) {
        if (closed) return
        val id = latest + 1
        if (queue.post(Runnable { play(id, seconds) })) {
            latest = id
            _active.value = true
        }
    }

    @Synchronized
    fun stop() {
        if (!closed && queue.post(Runnable { end() })) {
            latest++
            _active.value = false
        }
    }

    // RecordingShutdown runs on the main thread. Ignore late requests from the server.
    internal fun shutdown() {
        synchronized(this) {
            closed = true
            latest++
            _active.value = false
        }
        end()
    }

    private fun play(id: Long, seconds: Int) {
        if (synchronized(this) { id != latest }) return
        timeout?.let(queue::cancel)
        owner = id
        try {
            if (player == null) {
                val next = create()
                player = next
                next.prepare { if (player === next) finish(owner) }
                if (player !== next) return
                if (synchronized(this) { id != latest }) return end()
                raiseVolume()
                val started = synchronized(this) {
                    if (id == latest) {
                        next.start()
                        true
                    } else false
                }
                if (!started || player !== next) return end()
            }
            val timer = Runnable { finish(id, expired = true) }
            timeout = timer
            if (!queue.post(timer, seconds * 1000L)) finish(id)
        } catch (_: Exception) {
            finish(id)
        }
    }

    private fun finish(id: Long, expired: Boolean = false) {
        synchronized(this) {
            if (owner != id || (expired && id != latest)) return
            if (id == latest) _active.value = false
        }
        end()
    }

    private fun raiseVolume() {
        val before = volume.current()
        val max = volume.maximum()
        if (before < 0 || before >= max) return
        volume.set(max)
        // If both confirmation reads fail, cleanup can still check the level.
        restore = {
            if (volume.maximum() == max && volume.current() == max) volume.set(before)
        }
        val confirmed = try { volume.current() } catch (_: Exception) { volume.current() }
        if (confirmed != max) restore = null
    }

    private fun end() {
        timeout?.let(queue::cancel)
        timeout = null
        val old = player
        player = null
        val reset = restore
        restore = null
        try { old?.stop() } catch (_: Exception) {}
        try { old?.release() } catch (_: Exception) {}
        try { reset?.invoke() } catch (_: Exception) {}
    }
}

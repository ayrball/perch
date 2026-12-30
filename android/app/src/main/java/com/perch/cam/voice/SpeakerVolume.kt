package com.perch.cam.voice

import android.content.Context
import android.media.AudioManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlin.math.roundToInt

internal interface MediaVolume {
    fun current(): Int
    fun maximum(): Int
    fun set(level: Int)
}

class SpeakerVolume internal constructor(private val audio: MediaVolume, private val percent: () -> Int) {
    constructor(context: Context, percent: () -> Int) : this(object : MediaVolume {
        private val manager by lazy {
            context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        }

        override fun current() = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        override fun maximum() = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        override fun set(level: Int) = manager.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
    }, percent)

    private data class Change(val before: Int, val target: Int, val maximum: Int)
    private val users = mutableSetOf<Any>()
    private var change: Change? = null

    // Each caller releases only its own use, even if reset ran while it was suspended.
    @Synchronized
    fun raise(): () -> Unit {
        if (users.isEmpty()) change = attempt {
            val before = audio.current()
            val max = audio.maximum()
            if (before !in 1..max) return@attempt null
            val target = (max.toLong() * percent().coerceIn(0, 100) / 100.0).roundToInt().coerceIn(1, max)
            if (target == before) return@attempt null
            audio.set(target)
            val confirmed = attempt { audio.current() } ?: audio.current()
            if (confirmed == target) Change(before, target, max) else null
        }
        val user = Any()
        users.add(user)
        return { lower(user) }
    }

    @Synchronized
    private fun lower(user: Any) {
        if (users.remove(user) && users.isEmpty()) reset()
    }

    @Synchronized
    fun reset() {
        users.clear()
        val saved = change ?: return
        change = null
        attempt {
            if (audio.maximum() == saved.maximum && audio.current() == saved.target) {
                audio.set(saved.before)
            }
        }
    }

    private inline fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    internal suspend fun followCalls(sessions: Flow<Long?>, onCallStarted: () -> Unit, changed: () -> Unit) {
        var lowerCall: (() -> Unit)? = null
        try {
            sessions.collect { session ->
                if (session != null) {
                    // StateFlow can skip idle between two calls. Recheck playback but keep the volume.
                    onCallStarted()
                    if (lowerCall == null) lowerCall = raise()
                } else {
                    val release = lowerCall ?: return@collect
                    lowerCall = null
                    release()
                }
                changed()
            }
        } finally {
            lowerCall?.invoke()
        }
    }
}

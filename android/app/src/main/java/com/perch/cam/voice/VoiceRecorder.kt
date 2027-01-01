package com.perch.cam.voice

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.system.Os
import android.system.OsConstants

internal interface VisitorRecorder {
    val loudest: Int
    val seconds: Int
    fun start(reserved: VisitorFiles.Reserved): Boolean
    fun measure()
    fun stop(): Boolean
}

/** Records speech into a small file. The caller holds the microphone permission. */
internal class VoiceRecorder(private val context: Context) : VisitorRecorder {
    private var recorder: MediaRecorder? = null
    private var startedAt = 0L

    override var loudest = 0
        private set

    override val seconds: Int get() = if (recorder == null) 0 else ((System.nanoTime() - startedAt) / 1_000_000_000L).toInt()

    override fun start(reserved: VisitorFiles.Reserved): Boolean {
        stop()
        loudest = 0
        return try {
            // Open only the reserved empty file. Never create, truncate or follow a link here.
            if (!reserved.ownsFile()) return false
            val fd = Os.open(reserved.file.absolutePath, OsConstants.O_RDWR or OsConstants.O_NOFOLLOW, 0)
            try {
                val stat = Os.fstat(fd)
                val path = Os.lstat(reserved.file.absolutePath)
                if (stat.st_dev != path.st_dev || stat.st_ino != path.st_ino ||
                    !OsConstants.S_ISREG(stat.st_mode) || stat.st_size != 0L ||
                    stat.st_nlink.toLong() != 1L || !reserved.ownsFile()) return false
                @Suppress("DEPRECATION")
                val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
                recorder = r
                r.setAudioSource(MediaRecorder.AudioSource.MIC)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioChannels(1)
                r.setAudioSamplingRate(32_000)
                r.setAudioEncodingBitRate(48_000)
                r.setOutputFile(fd)
                r.prepare()
            } finally {
                Os.close(fd)
            }
            recorder!!.start()
            startedAt = System.nanoTime()
            true
        } catch (_: Exception) {
            release()
            false
        }
    }

    override fun measure() {
        loudest = maxOf(loudest, runCatching { recorder?.maxAmplitude }.getOrNull() ?: 0)
    }

    override fun stop(): Boolean {
        val r = recorder ?: return false
        return try {
            r.stop()
            release()
        } catch (_: Exception) {
            release()
            false
        }
    }

    private fun release(): Boolean {
        val r = recorder ?: return false
        recorder = null
        return try {
            r.release()
            true
        } catch (_: Exception) {
            false
        }
    }
}

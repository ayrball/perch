package com.perch.cam.voice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.perch.cam.data.PerchPreferences
import com.perch.cam.detection.AlertManager
import com.perch.cam.detection.DetectionPreferences
import com.perch.cam.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalTime

/** Decides when somebody has been in view long enough. Greets once per visit. */
class LingerPolicy {
    private var arrivedMs = -1L
    private var lastSeenMs = -1L
    private var greeted = false

    fun update(nowMs: Long, people: Int, delaySeconds: Int, allowed: Boolean = true, busy: Boolean = false): Boolean {
        if (!allowed) {
            arrivedMs = -1L
            return false
        }
        val away = if (lastSeenMs < 0) Long.MAX_VALUE else nowMs - lastSeenMs
        if (away >= NEW_VISIT_MS) greeted = false
        if (people == 0) return false
        // Somebody who turns away for a moment is still here.
        if (arrivedMs < 0 || away > SHORT_GAP_MS) arrivedMs = nowMs
        lastSeenMs = nowMs
        if (greeted || busy || nowMs - arrivedMs < delaySeconds * 1000L) return false
        greeted = true
        return true
    }

    private companion object {
        const val SHORT_GAP_MS = 8_000L
        const val NEW_VISIT_MS = 60_000L
    }
}

/** Speaks to a person who stays in view, and lets them leave a message. */
class Greeter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val preferences: PerchPreferences,
    private val messages: MessageStore,
    private val speaker: Speaker,
    private val alerts: AlertManager,
    /** Somebody is already talking to the visitor, or the siren sounds. */
    private val busy: () -> Boolean
) {
    private val options = DetectionPreferences(context)
    private val policy = LingerPolicy()
    private var previousZones = options.zones
    private var job: Job? = null
    val speaking get() = speaker.speaking
    @Volatile private var lastPersonMs = 0L

    /** Called for every look at the scene. */
    fun onPeople(people: Int) {
        val now = SystemClock.elapsedRealtime()
        if (people > 0) lastPersonMs = now
        val s = preferences.settingsFlow.value
        val zones = options.zones
        if (previousZones != zones) {
            previousZones = zones
            policy.update(now, 0, 0, allowed = false)
        }
        val allowed = s.greetingEnabled && zones != 0 && options.read().canGreet(LocalTime.now().hour)
        if (policy.update(now, people, s.greetingDelaySeconds, allowed, allowed && (busy() || speaking.value))) {
            scope.launch { greet(zones) }
        }
    }

    private fun greet(zones: Int) {
        if (job?.isActive == true) return
        job = scope.launch {
            val s = preferences.settingsFlow.value
            val local = options.read()
            if (!s.greetingEnabled || busy() || zones != local.zones || !local.canGreet(LocalTime.now().hour)) return@launch
            val message = messages.find(s.greetingMessageId) ?: messages.all().firstOrNull() ?: return@launch
            if (!speak(message)) return@launch
            alerts.onGreeted(message.name)
            if (s.takeMessages && PermissionHelper.hasAudioPermission(context) && !busy()) takeMessage()
        }
    }

    suspend fun speak(message: SavedMessage): Boolean =
        message.text?.let { speaker.say(it) } ?: messages.audio(message.id)?.let { speaker.play(it) } ?: false

    private suspend fun takeMessage() {
        if (!canRecord()) return // never ask somebody to talk to a phone that cannot record it
        if (!speaker.say("You can leave a message after the tone.") || !speaker.tone()) return
        val at = System.currentTimeMillis()
        val file = visitorMessage(context, at)
        val recorder = VoiceRecorder(context)
        if (!recorder.start(file)) return
        var usable = false
        var seconds = 0
        try {
            while (recorder.seconds < LONGEST_SECONDS && !busy()) {
                delay(250)
                recorder.measure()
                if (SystemClock.elapsedRealtime() - lastPersonMs > GONE_MS) break
            }
        } finally {
            seconds = recorder.seconds
            usable = recorder.stop() && seconds >= 2 && recorder.loudest > QUIET
            if (!usable) file.delete()
        }
        Log.d("Perch:Greeter", "Visitor message: $seconds s, loudest ${recorder.loudest}, kept=$usable")
        if (usable) alerts.onVisitorMessage(at, seconds)
    }

    /** Another app, or before Android 10 Perch's own video sound, may hold the microphone. */
    private fun canRecord(): Boolean {
        val test = File(context.cacheDir, "microphone_test.m4a")
        val recorder = VoiceRecorder(context)
        return recorder.start(test).also {
            recorder.stop()
            test.delete()
        }
    }

    companion object {
        private const val LONGEST_SECONDS = 30
        private const val GONE_MS = 7_000L
        /** Below this nobody spoke near the phone. */
        private const val QUIET = 1_500

        fun directory(context: Context) = File(context.filesDir, "visitor_messages")

        /** The recording that belongs to the event with this time. */
        fun visitorMessage(context: Context, timestamp: Long) = File(directory(context), "message_$timestamp.m4a")
    }
}

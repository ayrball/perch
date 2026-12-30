package com.perch.cam.voice

import android.content.Context
import android.os.SystemClock
import com.perch.cam.data.PerchPreferences
import com.perch.cam.detection.AlertManager
import com.perch.cam.detection.DetectionPreferences
import com.perch.cam.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
            val message = messages.greeting(s.greetingMessageId) ?: return@launch
            if (!speak(message)) return@launch
            alerts.onGreeted(message.name)
            takeMessage(zones)
        }
    }

    suspend fun speak(message: SavedMessage, requestedDuring: Long? = null): Boolean =
        message.text?.let { speaker.say(it, requestedDuring) }
            ?: messages.audio(message.id)?.let { speaker.play(it, requestedDuring) } ?: false

    private fun allowed(zones: Int): Boolean {
        val live = preferences.settingsFlow.value
        if (!live.greetingEnabled || !live.takeMessages || busy() || speaking.value ||
            !PermissionHelper.hasAudioPermission(context)) return false
        val local = options.read()
        return zones != 0 && zones == local.zones && local.canGreet(LocalTime.now().hour)
    }

    private suspend fun takeMessage(zones: Int) {
        if (!allowed(zones) || !canRecord(zones) || !allowed(zones)) return
        if (!speaker.say("You can leave a message after the tone.") || !allowed(zones) || !speaker.tone()) return
        withContext(Dispatchers.IO) {
            val directory = VisitorFiles.directory(context) ?: return@withContext
            val at = System.currentTimeMillis()
            recordVisitor(
                directory, VoiceRecorder(context),
                allowed = { allowed(zones) },
                gone = { SystemClock.elapsedRealtime() - lastPersonMs > GONE_MS },
                handOff = { seconds, reserved -> alerts.onVisitorMessage(at, seconds, reserved) }
            )
        }
    }

    /** Check microphone availability before inviting the visitor. */
    private suspend fun canRecord(zones: Int): Boolean = withContext(Dispatchers.IO) {
        val recorder = VoiceRecorder(context)
        val test = VisitorFiles.reserveCache(context) ?: return@withContext false
        try {
            currentCoroutineContext().ensureActive()
            allowed(zones) && recorder.start(test)
        } finally {
            recorder.stop()
            test.discard()
        }
    }

    companion object {
        private const val GONE_MS = 7_000L

        // The retention service catches storage failures and skips that pass.
        fun directory(context: Context): File = VisitorFiles.directory(context)
            ?: throw java.io.IOException("Visitor storage unavailable")

        fun visitorMessage(context: Context, timestamp: Long, visitorFileName: String?): File? =
            VisitorFiles.directory(context)?.let { VisitorFiles.resolve(it, timestamp, visitorFileName) }
    }
}

private const val LONGEST_SECONDS = 30
private const val QUIET = 1_500

internal suspend fun recordVisitor(
    directory: File,
    recorder: VisitorRecorder,
    allowed: () -> Boolean,
    gone: () -> Boolean,
    handOff: suspend (seconds: Int, reserved: VisitorFiles.Reserved) -> Unit
) {
    val reserved = VisitorFiles.reserve(directory) ?: return
    var handedOff = false
    try {
        val seconds: Int
        var stopped = false
        try {
            currentCoroutineContext().ensureActive()
            if (!allowed() || !recorder.start(reserved)) return
            while (recorder.seconds < LONGEST_SECONDS) {
                delay(250)
                if (!allowed()) return
                recorder.measure()
                if (gone()) break
            }
            seconds = recorder.seconds
        } finally {
            stopped = recorder.stop()
        }
        currentCoroutineContext().ensureActive()
        if (!stopped || seconds < 2 || recorder.loudest <= QUIET || !reserved.ownsFile() || !allowed()) return
        currentCoroutineContext().ensureActive()
        // AlertSaver now owns cleanup, including cancellation while waiting to insert.
        handedOff = true
        handOff(seconds, reserved)
    } finally {
        if (!handedOff) reserved.discard()
    }
}

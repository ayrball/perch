package com.perch.cam.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.VisitorFiles
import com.perch.cam.voice.VisitorRecorder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Main-thread controls. One IO coroutine owns the recorder and file through cleanup. */
internal class DraftCapture(
    private val recorder: VisitorRecorder,
    private val reserve: () -> VisitorFiles.Reserved?
) {
    private var job: Job? = null
    private var stopRequest: CompletableDeferred<Unit>? by mutableStateOf(null)
    val recording get() = stopRequest != null

    fun stop() { stopRequest?.complete(Unit) }
    fun cancel() { job?.cancel() }

    fun start(
        scope: CoroutineScope,
        onSeconds: (Int) -> Unit,
        onDraft: (VoiceDraft) -> Unit,
        onError: (String) -> Unit
    ) {
        if (recording) return
        val stop = CompletableDeferred<Unit>()
        stopRequest = stop
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val ui = coroutineContext.minusKey(Job)
            // Keep ownership until delivery, including cancellation on the return to Main.
            var audio: ByteArray? = null
            var length = 0
            try {
                val error = withContext(Dispatchers.IO) {
                    val draft = reserve() ?: return@withContext "Could not create the recording. Check available storage."
                    try {
                        ensureActive()
                        if (stop.isCompleted) return@withContext null
                        if (!recorder.start(draft)) return@withContext "The microphone is in use by another app."
                        var stopped = false
                        var lastSecond = -1
                        var tick: Job? = null
                        try {
                            while (!stop.isCompleted) {
                                ensureActive()
                                val elapsed = recorder.seconds
                                if (elapsed >= MessageStore.MAX_SECONDS) break
                                if (elapsed != lastSecond) {
                                    lastSecond = elapsed
                                    // Never wait for Main before stopping the microphone.
                                    tick?.cancel()
                                    tick = launch(ui) {
                                        if (!stop.isCompleted) onSeconds(elapsed)
                                    }
                                }
                                withTimeoutOrNull(200L) { stop.await() }
                            }
                            length = recorder.seconds
                        } finally {
                            tick?.cancel()
                            stopped = recorder.stop()
                        }
                        ensureActive()
                        if (length < 1) return@withContext "That was too short. Record for at least 1 second."
                        if (stopped) audio = draft.readDraft()
                        if (audio == null) "Could not read the recording. Record it again." else null
                    } finally {
                        draft.discard()
                    }
                }
                ensureActive()
                if (error != null) onError(error)
                audio?.let {
                    onDraft(VoiceDraft(it, length))
                    audio = null
                }
            } finally {
                audio?.fill(0)
                stopRequest = null
            }
        }
    }
}

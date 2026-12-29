package com.perch.cam.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.viewerErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class VoiceDraft(val audio: ByteArray, val seconds: Int) {
    var name by mutableStateOf("")
    var problem by mutableStateOf<String?>(null)
        private set
    var uncertain by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    private var disposed = false

    // One editor per opening or failed attempt. Old button callbacks cannot submit again.
    class Editor
    var editor by mutableStateOf<Editor?>(Editor())
        private set

    fun reopen() {
        if (!disposed && editor == null) editor = Editor()
    }

    fun hide(from: Editor) {
        if (editor === from && !saving) editor = null
    }

    fun dispose() {
        disposed = true
        editor = null
    }

    suspend fun save(
        from: Editor,
        messages: MessageListState,
        retryConfirmed: Boolean,
        confirm: (String) -> Unit,
        write: suspend (String, ByteArray, Int) -> Unit
    ) {
        if (editor !== from || saving || messages.changing || (uncertain && !retryConfirmed)) return
        currentCoroutineContext().ensureActive()
        saving = true
        try {
            messages.change(null, {
                dispose()
                confirm(it)
            }) {
                write(name.trim().ifEmpty { "Voice message" }, audio, seconds)
                currentCoroutineContext().ensureActive()
                if (disposed) throw CancellationException()
            }
        } catch (e: CancellationException) {
            if (!disposed) uncertain = true
            throw e
        } catch (e: Exception) {
            if (disposed) return
            // A later rejection cannot rule out an earlier successful write.
            if (e !is CameraHttpException || e.status >= 500) uncertain = true
            problem = if (e is CameraHttpException && e.status == 400)
                messages.limitNote ?: viewerErrorMessage(e)
            else viewerErrorMessage(e)
        } finally {
            saving = false
            if (!disposed) editor = Editor()
        }
    }
}

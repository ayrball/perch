package com.perch.cam.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Hearing
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.perch.cam.util.PermissionHelper
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.LinkState
import com.perch.cam.viewer.viewerErrorMessage
import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.SavedMessage
import com.perch.cam.voice.VisitorFiles
import com.perch.cam.voice.VoiceRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException

internal fun messageChangeError(e: Exception): String =
    if (e is CameraHttpException && e.status == 500)
        "The camera may have saved the change. Refresh the list before trying again."
    else viewerErrorMessage(e)

// SavedMessage.ID excludes colons. "new" itself is a valid saved message ID.
internal const val DRAFT_VOICE_KEY = "draft:voice"

internal fun LinkState.deniesOwner(revision: Long? = null): Boolean = when (this) {
    LinkState.SignedOut -> true
    is LinkState.Online -> status.access != "owner" || (revision != null && ownerRevision != revision)
    LinkState.Connecting, LinkState.Unreachable -> false
}

internal class MessageListState(
    private val player: VoicePlayer = VoicePlayer(),
    private val onDenied: (() -> Unit)? = null,
    private val read: suspend () -> List<SavedMessage>
) {
    var rows by mutableStateOf<List<SavedMessage>?>(null)
        private set

    var denied = false
        private set

    // The shared status poll must stay active even after watch() has a complete list.
    suspend fun watchAccess(states: StateFlow<LinkState>) {
        states.first { it.deniesOwner() }
        deny()
    }

    private fun deny() {
        if (onDenied == null || denied) return
        denied = true
        revision++
        rows = null
        player.stop()
        onDenied()
    }

    // An action can receive a refusal before the next status poll.
    suspend fun <T> request(action: suspend () -> T): T {
        if (denied) throw CancellationException()
        try {
            val result = action()
            if (denied) throw CancellationException()
            return result
        } catch (e: CameraHttpException) {
            if (e.deniesAccess) deny()
            throw e
        }
    }

    private fun hasAudio(key: String): Boolean =
        key == DRAFT_VOICE_KEY || rows.orEmpty().any { it.id == key && it.isVoice }

    fun canPlay(key: String, recording: Boolean): Boolean = !denied && !recording && hasAudio(key)

    suspend fun playIfAllowed(key: String, recording: Boolean, load: suspend () -> ByteArray) {
        if (canPlay(key, recording)) player.play(key) { request(load) }
    }

    private fun updateRows(latest: List<SavedMessage>?) {
        rows = latest
        // Stop immediately, even if the refresh after a deletion is still pending.
        val key = player.playing ?: return
        if (!hasAudio(key)) player.stop()
    }

    var refreshProblem by mutableStateOf<String?>(null)
        private set
    var changing by mutableStateOf(false)
        private set
    private var revision = 0
    private var storageError by mutableStateOf(false)
    val shouldRetryRead: Boolean get() = !denied && rows == null && !storageError

    // Another viewer may have freed space since the last refresh. Never gate writes on this count.
    val limitNote: String?
        get() = if (rows.orEmpty().size >= MessageStore.MAX_MESSAGES)
            "The list holds ${MessageStore.MAX_MESSAGES} messages. Delete one to make room." else null

    suspend fun watch(retryMs: Long = 3000L) {
        if (rows == null) refresh()
        while (true) {
            snapshotFlow { shouldRetryRead }.first { it }
            delay(retryMs)
            if (shouldRetryRead) refresh()
        }
    }

    suspend fun refresh() {
        val requestId = ++revision
        try {
            val latest = request(read)
            if (requestId != revision) return
            updateRows(latest)
            storageError = false
            refreshProblem = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (requestId != revision) return
            storageError = e is CameraHttpException && e.status == 500
            if (storageError) {
                updateRows(null)
                refreshProblem = "Check storage on the camera phone. Then tap Refresh list. Do not clear app data."
            } else {
                refreshProblem = if (rows == null) viewerErrorMessage(e) else "Could not refresh the message list."
            }
        }
    }

    // Keep only fingerprints for this panel. Each uncertain attempt needs fresh consent.
    class TextRetry
    private val uncertainTexts = mutableMapOf<ByteString, TextRetry>()

    suspend fun storeText(
        draft: String,
        retry: TextRetry?,
        confirm: (String) -> Unit,
        write: suspend (String) -> Unit
    ): TextRetry? {
        val words = draft.trim()
        if (changing || words.isEmpty()) return null
        val key = words.encodeUtf8().sha256()
        val pending = uncertainTexts[key]
        if (retry == null && pending != null) return pending
        if (retry !== pending) return null

        change(null, confirm) {
            if (pending != null) uncertainTexts[key] = TextRetry()
            try {
                write(words)
                uncertainTexts.remove(key)
            } catch (e: IOException) {
                if (pending == null && (e !is CameraHttpException || e.status in 500..599))
                    uncertainTexts[key] = TextRetry()
                throw e
            }
        }
        return null
    }

    suspend fun change(removedId: String?, confirm: (String) -> Unit, write: suspend () -> Unit) {
        // Main thread: guard before the first suspension, even before the buttons redraw.
        if (changing) return
        changing = true
        try {
            try {
                request(write)
            } catch (e: CameraHttpException) {
                // A full list and an invalid message both return 400. Check the count.
                if (removedId == null && e.status == 400) refresh()
                throw e
            }
            updateRows(rows.orEmpty().filterNot { it.id == removedId })
            confirm(if (removedId == null) "Stored." else "Deleted.")
            refresh()
        } finally {
            changing = false
        }
    }
}

@Composable
fun MessagesScreen(link: CameraLink, onBack: () -> Unit) = Screen {
    TopBar("Messages", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        Note("Tap a message and ${link.name} says it out loud.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        MessagesPanel(link, onDenied = if (link.access != null) onBack else null)
    }
}

/** Everything the camera phone can say: stored messages, a new text, or a recording of your own voice. */
@Composable
fun ColumnScope.MessagesPanel(link: CameraLink, onDenied: (() -> Unit)? = null) = key(link) {
    LinkedMessagesPanel(link, onDenied)
}

@Composable
private fun ColumnScope.LinkedMessagesPanel(link: CameraLink, onDenied: (() -> Unit)?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val player = rememberVoicePlayer()
    val capture = remember { DraftCapture(VoiceRecorder(context)) { VisitorFiles.reserveCache(context) } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Standalone viewer drafts belong only to this opening, never to restored Android state.
    var text by if (onDenied != null) remember { mutableStateOf("") } else rememberSaveable { mutableStateOf("") }
    var voice by remember { mutableStateOf<VoiceDraft?>(null) }
    val messages = remember(link, player, capture) {
        val close = onDenied?.let { leave ->
            {
                capture.cancel()
                voice?.dispose()
                voice = null
                text = ""
                leave()
            }
        }
        MessageListState(player, close, link.client::messages)
    }
    var note by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    val recording = capture.recording
    var seconds by remember { mutableIntStateOf(0) }
    var removing by remember { mutableStateOf<SavedMessage?>(null) }

    fun perform(errorMessage: (Exception) -> String = ::viewerErrorMessage, action: suspend () -> Unit) =
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                note = errorMessage(e)
            }
        }

    fun play(key: String, onError: (String) -> Unit, load: suspend () -> ByteArray) {
        if (!messages.canPlay(key, recording)) return
        if (player.playing == key) {
            player.stop()
            return
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                messages.playIfAllowed(key, capture.recording, load)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(if (e is VoicePlaybackException) "The message can't be played now." else viewerErrorMessage(e))
            }
        }
    }

    fun confirmed(message: String?) { failed = false; note = message }

    fun run(done: String? = null, action: suspend () -> Unit) = perform {
        messages.request(action)
        confirmed(done)
    }

    var textWarning by remember { mutableStateOf<MessageListState.TextRetry?>(null) }
    fun storeText(retry: MessageListState.TextRetry? = null) {
        val draft = text
        perform({ e ->
            if (e is CameraHttpException && e.status == 400 && messages.limitNote != null)
                "The camera rejected the message." else messageChangeError(e)
        }) {
            textWarning = messages.storeText(draft, retry, {
                if (text == draft) text = ""
                confirmed(it)
            }) { words ->
                note = null
                link.client.addTextMessage(words)
            }
        }
    }

    if (onDenied != null) WhileVisible(messages) { messages.watchAccess(link.state) }
    WhileVisible(messages) { messages.watch() }

    fun startRecording() {
        if (messages.denied || capture.recording || voice != null) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        player.stop()
        note = null
        seconds = 0
        capture.start(scope, onSeconds = { seconds = it }, onDraft = { voice = it }) {
            failed = true
            note = it
        }
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startRecording() else { failed = true; note = "Allow the microphone for Perch in Android's settings to record your voice." }
    }
    // Observe STOP even if the app leaves before the next recomposition.
    DisposableEffect(lifecycle, capture) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) capture.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            capture.cancel()
        }
    }
    DisposableEffect(capture) { onDispose { voice?.dispose() } }
    val say: () -> Unit = {
        val words = text.trim()
        if (words.isNotEmpty()) run("${link.name} says it now.") { link.client.say(words); text = "" }
    }
    OutlinedTextField(
        text, { if (it.length <= MessageStore.MAX_TEXT) text = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        placeholder = { Text("Type something to say") }, shape = RoundedCornerShape(16.dp), maxLines = 3,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { say() })
    )
    Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MainButton("Say it", enabled = text.isNotBlank(), onClick = say)
        QuietButton("Store it", enabled = text.isNotBlank() && !messages.changing) {
            storeText()
        }
    }
    textWarning?.let { retry ->
        Confirm("Store another copy?", "The camera may already have this message. Retrying could create a duplicate.",
            "Retry anyway", { textWarning = null }) { storeText(retry) }
    }
    val recordingLabel = when {
        voice != null -> "Open voice draft"
        recording -> "Stop, $seconds s"
        else -> "Record your voice"
    }
    QuietButton(recordingLabel, Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp), danger = recording) {
        if (voice != null) { player.stop(); voice?.reopen() }
        else if (recording) capture.stop()
        else if (PermissionHelper.hasAudioPermission(context)) startRecording()
        else microphone.launch(Manifest.permission.RECORD_AUDIO)
    }
    note?.let { Note(it, Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp), danger = failed) }

    messages.refreshProblem?.let { Note(it, Modifier.padding(horizontal = 16.dp), danger = true) }
    messages.limitNote?.let { Note(it, Modifier.padding(horizontal = 16.dp)) }
    QuietButton("Refresh list", Modifier.padding(horizontal = 16.dp)) {
        scope.launch { messages.refresh() }
    }

    messages.rows.orEmpty().forEach { m ->
        Line()
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = "Say it") { run("${link.name} says it now.") { link.client.playMessage(m.id) } }
                .heightIn(min = 60.dp).padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.AutoMirrored.Outlined.VolumeUp, null, tint = palette.accent)
            Column(Modifier.weight(1f)) {
                Text(m.name, fontSize = 16.sp, lineHeight = 21.sp)
                if (m.isVoice) Note("Your voice, ${m.seconds} s")
            }
            if (m.isVoice) IconButton({
                if (recording) return@IconButton
                note = null
                play(m.id, { failed = true; note = it }) { link.client.messageAudio(m.id) }
            }, enabled = !recording) { Icon(if (player.playing == m.id) Icons.Outlined.Stop else Icons.Outlined.Hearing, if (player.playing == m.id) "Stop" else "Hear it on this phone") }
            IconButton({ removing = m }, enabled = !messages.changing) { Icon(Icons.Outlined.Delete, "Delete ${m.name}", tint = palette.muted) }
        }
    }

    removing?.let { m ->
        Confirm("Delete this message?", m.name, "Delete", { removing = null }) {
            perform(::messageChangeError) {
                messages.change(m.id, ::confirmed) {
                    note = null
                    link.client.removeMessage(m.id)
                }
            }
        }
    }
    val draft = voice ?: return
    val editor = draft.editor ?: return
    var previewProblem by remember(editor) { mutableStateOf<String?>(null) }
    var warn by remember(editor) { mutableStateOf(false) }

    fun backToList() {
        if (draft.editor !== editor || draft.saving) return
        player.stop()
        draft.hide(editor)
    }

    fun store(retry: Boolean) {
        scope.launch {
            draft.save(editor, messages, retry, {
                voice = null
                confirmed(it)
            }) { name, audio, length ->
                player.stop()
                note = null
                link.client.addVoiceMessage(name, audio, length)
            }
        }
    }

    if (warn) {
        Confirm("Store another copy?", "The camera may already have this message. Retrying could create a duplicate.",
            "Retry anyway", { warn = false }) { store(true) }
        return
    }
    AlertDialog(
        onDismissRequest = ::backToList,
        shape = RoundedCornerShape(24.dp),
        title = { Text("Store your message", fontSize = 20.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(draft.name, {
                    if (draft.editor === editor && !draft.saving) draft.name = it.take(60)
                }, enabled = !draft.saving,
                    singleLine = true, shape = RoundedCornerShape(16.dp), placeholder = { Text("Name, such as Come in") })
                TextButton({
                    if (draft.editor === editor && !draft.saving) {
                        previewProblem = null
                        play(DRAFT_VOICE_KEY, { previewProblem = it }) { draft.audio }
                    }
                }, enabled = !draft.saving) { Text(if (player.playing == DRAFT_VOICE_KEY) "Stop" else "Listen first") }
                previewProblem?.let { Note(it, danger = true) }
                draft.problem?.let { Note(it, danger = true) }
                if (draft.uncertain) Note("The camera may have saved this message. Refresh the list before retrying.", danger = true)
                TextButton(::backToList, enabled = !draft.saving) { Text("Back to list") }
            }
        },
        confirmButton = {
            TextButton({
                if (draft.uncertain) warn = true else store(false)
            }, enabled = !draft.saving && !messages.changing) { Text(if (draft.uncertain) "Retry" else "Store") }
        },
        dismissButton = {
            TextButton({
                if (draft.editor === editor && !draft.saving) {
                    player.stop()
                    draft.dispose()
                    voice = null
                }
            }, enabled = !draft.saving) { Text("Discard") }
        }
    )
}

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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.perch.cam.util.PermissionHelper
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraLink
import com.perch.cam.voice.MessageStore
import com.perch.cam.voice.SavedMessage
import com.perch.cam.voice.VoiceRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun MessagesScreen(link: CameraLink, onBack: () -> Unit) = Screen {
    TopBar("Messages", onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        Note("Tap a message and ${link.name} says it out loud.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        MessagesPanel(link)
    }
}

/** Everything the camera phone can say: stored messages, a new text, or a recording of your own voice. */
@Composable
fun ColumnScope.MessagesPanel(link: CameraLink) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val player = rememberVoicePlayer()
    val recorder = remember { VoiceRecorder(context) }
    val file = remember { File(context.cacheDir, "voice_new.m4a") }
    var messages by remember(link) { mutableStateOf<List<SavedMessage>?>(null) }
    var text by rememberSaveable { mutableStateOf("") }
    var note by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var seconds by remember { mutableIntStateOf(0) }
    var naming by remember { mutableStateOf<Int?>(null) }
    var removing by remember { mutableStateOf<SavedMessage?>(null) }

    fun run(done: String? = null, action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
                failed = false
                note = done
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                note = if (e is CameraHttpException) e.message else "Can't reach ${link.name}."
            }
        }
    }

    WhileVisible(link) {
        while (messages == null) {
            try {
                messages = link.client.messages()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
                note = "Can't reach ${link.name}."
                delay(3_000)
            }
        }
        if (failed) { failed = false; note = null }
    }

    fun stopRecording() {
        val length = recorder.seconds
        recording = false
        if (recorder.stop() && length >= 1) naming = length else { failed = true; note = "That was too short. Record for at least 1 second." }
    }

    fun startRecording() {
        player.stop()
        note = null
        recording = recorder.start(file)
        if (!recording) { failed = true; note = "The microphone is in use by another app." }
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startRecording() else { failed = true; note = "Allow the microphone for Perch in Android's settings to record your voice." }
    }
    // Leaving the screen, also for a moment, ends a recording.
    WhileVisible(recording) {
        try {
            while (recording) {
                seconds = recorder.seconds
                if (seconds >= MessageStore.MAX_SECONDS) stopRecording()
                delay(200)
            }
        } finally {
            if (recording) { recorder.stop(); recording = false }
        }
    }
    DisposableEffect(recorder) { onDispose { recorder.stop(); file.delete() } }

    val say = {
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
        QuietButton("Store it", enabled = text.isNotBlank()) {
            run("Stored.") { link.client.addTextMessage(text.trim()); text = ""; messages = link.client.messages() }
        }
    }
    QuietButton(if (recording) "Stop, $seconds s" else "Record your voice", Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp), danger = recording) {
        if (recording) stopRecording()
        else if (PermissionHelper.hasAudioPermission(context)) startRecording()
        else microphone.launch(Manifest.permission.RECORD_AUDIO)
    }
    note?.let { Note(it, Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp), danger = failed) }

    messages.orEmpty().forEach { m ->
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
                if (player.playing == m.id) player.stop() else run { player.play(m.id, link.client.messageAudio(m.id)) }
            }) { Icon(if (player.playing == m.id) Icons.Outlined.Stop else Icons.Outlined.Hearing, if (player.playing == m.id) "Stop" else "Hear it on this phone") }
            IconButton({ removing = m }) { Icon(Icons.Outlined.Delete, "Delete ${m.name}", tint = palette.muted) }
        }
    }

    removing?.let { m ->
        Confirm("Delete this message?", m.name, "Delete", { removing = null }) {
            run { link.client.removeMessage(m.id); messages = link.client.messages() }
        }
    }
    naming?.let { length ->
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = {},
            shape = RoundedCornerShape(24.dp),
            title = { Text("Store your message", fontSize = 20.sp) },
            text = {
                Column {
                    OutlinedTextField(name, { name = it.take(60) }, singleLine = true, shape = RoundedCornerShape(16.dp), placeholder = { Text("Name, such as Come in") })
                    TextButton({ if (player.playing == "new") player.stop() else run { player.play("new", file.readBytes()) } }) {
                        Text(if (player.playing == "new") "Stop" else "Listen first")
                    }
                }
            },
            confirmButton = {
                TextButton({
                    player.stop()
                    naming = null
                    run("Stored.") {
                        link.client.addVoiceMessage(name.trim().ifEmpty { "Voice message" }, file.readBytes(), length)
                        messages = link.client.messages()
                    }
                }) { Text("Store") }
            },
            dismissButton = { TextButton({ player.stop(); naming = null }) { Text("Discard") } }
        )
    }
}

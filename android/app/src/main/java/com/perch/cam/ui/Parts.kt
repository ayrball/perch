package com.perch.cam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.perch.cam.data.ViewerMode

@Composable
fun TopBar(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back") }
        }
        Text(
            title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = if (onBack == null) 16.dp else 4.dp).semantics { heading() }
        )
        actions()
    }
}

/** Wall and Day are two views of the same cameras; Settings is only here. */
@Composable
fun ModeBar(mode: ViewerMode, onMode: (ViewerMode) -> Unit, onSettings: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).height(48.dp).clip(CircleShape).background(palette.quiet).padding(4.dp).selectableGroup()
        ) {
            ViewerMode.entries.forEach { m ->
                val on = m == mode
                Box(
                    Modifier.weight(1f).fillMaxHeight().clip(CircleShape)
                        .background(if (on) palette.selected else Color.Transparent)
                        .selectable(selected = on, role = Role.Tab, onClick = { onMode(m) }),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (m == ViewerMode.WALL) "Wall" else "Day",
                        fontSize = 15.sp, fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                        color = if (on) palette.ink else palette.muted
                    )
                }
            }
        }
        IconButton(onClick = onSettings, modifier = Modifier.padding(start = 8.dp)) {
            Icon(Icons.Outlined.Settings, contentDescription = "Settings")
        }
    }
}

@Composable
fun MainButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick, modifier.heightIn(min = 54.dp), enabled = enabled, shape = CircleShape,
        elevation = null
    ) { Text(text, fontSize = 16.sp, fontWeight = FontWeight.Medium) }
}

@Composable
fun QuietButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    Button(
        onClick, modifier.heightIn(min = 54.dp), enabled = enabled, shape = CircleShape, elevation = null,
        colors = ButtonDefaults.buttonColors(containerColor = palette.quiet, contentColor = if (danger) palette.danger else palette.ink)
    ) { Text(text, fontSize = 16.sp) }
}

@Composable
fun Line() = HorizontalDivider(color = palette.line, thickness = 1.dp)

@Composable
fun Note(text: String, modifier: Modifier = Modifier, danger: Boolean = false) =
    Text(text, modifier, fontSize = 14.sp, lineHeight = 20.sp, color = if (danger) palette.danger else palette.muted)

@Composable
fun GroupTitle(text: String) = Text(
    text, Modifier.padding(start = 16.dp, end = 16.dp, top = 32.dp, bottom = 6.dp).semantics { heading() },
    fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = palette.ink
)

@Composable
fun ValueRow(label: String, value: String, enabled: Boolean = true, icon: ImageVector? = null, danger: Boolean = false, onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
    ) {
        Row(Modifier.weight(1f, fill = false).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) Icon(icon, null, Modifier.padding(end = 16.dp).size(24.dp), tint = palette.muted)
            Text(label, fontSize = 16.sp)
        }
        Text(
            value, Modifier.weight(1f, fill = false), fontSize = 16.sp, maxLines = 2, textAlign = TextAlign.End, overflow = TextOverflow.Ellipsis,
            color = if (danger) palette.danger else if (onClick != null && enabled) palette.accent else palette.muted
        )
    }
}

// A viewer can read confirmed settings during an outage. Only the remote form overrides this.
internal val LocalSettingsEnabled = staticCompositionLocalOf { true }

@Composable
fun SwitchRow(label: String, on: Boolean, note: String? = null, onChange: (Boolean) -> Unit) {
    val enabled = LocalSettingsEnabled.current
    Row(
        Modifier.fillMaxWidth().toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 16.sp)
            if (note != null) Note(note)
        }
        Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

/** A row that opens a list of choices. */
@Composable
fun <T> ChoiceRow(label: String, options: List<Pair<T, String>>, current: T, shown: String? = null, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ValueRow(label, shown ?: options.firstOrNull { it.first == current }?.second ?: "$current",
        enabled = LocalSettingsEnabled.current) { open = true }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text(label, fontSize = 20.sp) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    options.forEach { (value, text) ->
                        Row(
                            Modifier.fillMaxWidth().selectable(value == current, role = Role.RadioButton) {
                                open = false
                                if (value != current) onPick(value)
                            }.heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = value == current, onClick = null)
                            Text(text, Modifier.padding(start = 12.dp), fontSize = 16.sp)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Cancel") } }
        )
    }
}

/** A row that opens a text field; nothing is saved until Save. [check] returns a problem or null. */
@Composable
fun TextRow(
    label: String,
    value: String,
    shown: String = value,
    hint: String = "",
    transformation: VisualTransformation = VisualTransformation.None,
    check: (String) -> String? = { null },
    onSave: (String) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    ValueRow(label, shown, enabled = LocalSettingsEnabled.current) { open = true }
    if (open) {
        var text by remember { mutableStateOf(value) }
        val problem = check(text.trim())
        AlertDialog(
            onDismissRequest = { open = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text(label, fontSize = 20.sp) },
            text = {
                OutlinedTextField(
                    text, { text = it }, singleLine = true, shape = RoundedCornerShape(16.dp), placeholder = { Text(hint) }, visualTransformation = transformation,
                    isError = problem != null, supportingText = problem?.let { { Text(it) } }
                )
            },
            confirmButton = {
                TextButton(enabled = problem == null, onClick = { open = false; onSave(text.trim()) }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } }
        )
    }
}

@Composable
fun Confirm(title: String, text: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    shape = RoundedCornerShape(24.dp),
    title = { Text(title, fontSize = 20.sp) },
    text = { Text(text, fontSize = 15.sp, lineHeight = 21.sp) },
    confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(action, color = palette.danger) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
)

/** A round control on or under a live picture. */
@Composable
fun RoundButton(icon: ImageVector, label: String, modifier: Modifier = Modifier, on: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(Modifier.size(52.dp).clip(CircleShape).background(if (on) palette.accent else palette.quiet), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = if (on) palette.onAccent else if (enabled) palette.ink else palette.muted)
        }
        Text(label, Modifier.padding(top = 6.dp), fontSize = 13.sp, color = if (enabled) palette.ink else palette.muted, maxLines = 1)
    }
}

/** Two or three choices side by side. */
@Composable
fun <T> Segments(options: List<Pair<T, String>>, current: T, modifier: Modifier = Modifier, onPick: (T) -> Unit) {
    Row(modifier.fillMaxWidth().height(48.dp).clip(CircleShape).background(palette.quiet).padding(4.dp).selectableGroup()) {
        options.forEach { (value, text) ->
            val on = value == current
            Box(
                Modifier.weight(1f).fillMaxHeight().clip(CircleShape).background(if (on) palette.selected else Color.Transparent)
                    .selectable(selected = on, role = Role.RadioButton, onClick = { onPick(value) }),
                contentAlignment = Alignment.Center
            ) { Text(text, fontSize = 15.sp, fontWeight = if (on) FontWeight.Medium else FontWeight.Normal, color = if (on) palette.ink else palette.muted) }
        }
    }
}

/** A row with a slider. [onChange] runs while it moves, [onDone] when the finger lifts. */
@Composable
fun SliderRow(
    label: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String,
    onDone: () -> Unit = {}, onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontSize = 16.sp)
            Text(shown, fontSize = 16.sp, color = palette.muted)
        }
        Slider(
            value.coerceIn(range.start, range.endInclusive), onChange, valueRange = range, onValueChangeFinished = onDone,
            enabled = LocalSettingsEnabled.current,
            colors = SliderDefaults.colors(thumbColor = palette.accent, activeTrackColor = palette.accent, inactiveTrackColor = palette.line),
            modifier = Modifier.semantics { contentDescription = label; stateDescription = shown }
        )
    }
}

package com.perch.cam.ui

import android.view.WindowManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.perch.cam.viewer.CameraStore

@Composable
fun ViewerOptions() {
    val viewer = LocalViewer.current
    GroupTitle("Viewer")
    SwitchRow("Lock viewer", viewer.lockEnabled, "Unlock with your device when you return to Perch. Alerts hide camera names, event details and photos even when your phone is unlocked.") {
        if (it) viewer.authenticate(enable = true) else viewer.disableLock()
    }
    if (viewer.manualClearRequired) {
        Note("Perch cannot find every old alert. Clear old Perch alerts in Android. Clear snoozed alerts when they return.",
            Modifier.padding(16.dp), danger = true)
        QuietButton("I cleared the old alerts", Modifier.padding(horizontal = 16.dp)) {
            viewer.confirmManualClear()
        }
    }
    Line()
    SwitchRow("Full screen in landscape", viewer.fullscreen, "Hide controls on the wall and live picture.", viewer::useFullscreen)
    if (viewer.supportsPip) {
        Line()
        SwitchRow("Picture-in-picture", viewer.allowPip, "Show the floating window button on the live picture.", viewer::usePip)
    }
    Line()
    ChoiceRow("Wall layout", WallLayout.entries.map { it to it.label }, viewer.layout, onPick = viewer::chooseLayout)
    val cameras by CameraStore.get(LocalContext.current).cameras.collectAsState()
    if (cameras.size < 2) return
    GroupTitle("Camera Order")
    val byId = cameras.associateBy { it.id }
    val ids = cameraOrder(viewer.order, cameras.map { it.id })
    ids.forEachIndexed { index, id ->
        val name = byId.getValue(id).name
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f))
            IconButton({ viewer.reorder(ids.moveCamera(id, -1)) }, enabled = index > 0) {
                Icon(Icons.Outlined.KeyboardArrowUp, "Move $name up")
            }
            IconButton({ viewer.reorder(ids.moveCamera(id, 1)) }, enabled = index < ids.lastIndex) {
                Icon(Icons.Outlined.KeyboardArrowDown, "Move $name down")
            }
        }
    }
}

@Composable
internal fun SecureViewer() {
    val window = LocalViewer.current.window
    DisposableEffect(window) {
        val alreadySecure = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (!alreadySecure) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@Composable
internal fun ViewerLocked() = Screen {
    val viewer = LocalViewer.current
    Column(Modifier.padding(24.dp)) {
        GroupTitle("Viewer Locked")
        MainButton("Unlock Viewer", enabled = !viewer.busy) { viewer.authenticate() }
    }
}

@Composable
internal fun HideSystemBars() {
    val window = LocalViewer.current.window
    DisposableEffect(window) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val previous = controller.systemBarsBehavior
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = previous
        }
    }
}

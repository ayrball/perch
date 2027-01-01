package com.perch.cam.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.perch.cam.streaming.PeerFactory
import com.perch.cam.viewer.CameraLink
import com.perch.cam.viewer.LinkState
import com.perch.cam.viewer.LiveConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/** Runs [block] while the app is on screen, and stops it (video, polling) as soon as it is not. */
@Composable
fun WhileVisible(vararg keys: Any?, block: suspend CoroutineScope.() -> Unit) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, *keys) { owner.repeatOnLifecycle(Lifecycle.State.STARTED, block) }
}

@Composable
fun <T> StateFlow<T>.whileVisible(): State<T> {
    val owner = LocalLifecycleOwner.current
    // Restarting the producer alone retains its previous value until the first emission.
    return key(this) {
        val initial = remember(this) { value }
        produceState(initial, owner) {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) { collect { value = it } }
        }
    }
}

/** One camera's live picture. [fill] crops it to the space; otherwise all of it shows. */
@Composable
fun LiveView(
    link: CameraLink, state: LinkState, modifier: Modifier = Modifier, fill: Boolean = true, corner: Dp = 0.dp,
    onLive: (Boolean) -> Unit = {}, overlay: @Composable BoxScope.() -> Unit = {}
) {
    val around = palette.background
    val context = LocalContext.current
    val renderer = remember(link) {
        SurfaceViewRenderer(context).apply {
            init(PeerFactory.egl.eglBaseContext, null)
            // With it, the picture kept its old size after the phone turned.
            setEnableHardwareScaler(false)
        }
    }
    var problem by remember(link) { mutableStateOf<String?>("Connecting") }
    DisposableEffect(renderer) { onDispose { renderer.release() } }

    // Waits for the address search, so a camera that is away costs no video attempts.
    val online = state is LinkState.Online
    if (online) {
        WhileVisible(link, renderer) {
            withContext(Dispatchers.Default) { LiveConnection(context, link.client).play(renderer) { problem = it } }
        }
    }

    val unavailable = (state as? LinkState.Online)?.status?.cameraUnavailable == true
    val live = online && problem == null && !unavailable
    LaunchedEffect(live) { onLive(live) }

    Box(modifier.clipToBounds().background(around), contentAlignment = Alignment.Center) {
        // Without cropping, this box is exactly as large as the picture, and so is what lies over it.
        Box(if (fill) Modifier.fillMaxSize() else Modifier) {
          // AndroidView keeps its factory result until its key changes.
          key(renderer) {
              AndroidView(
                  factory = { renderer },
                  update = {
                      it.setScalingType(
                          if (fill) RendererCommon.ScalingType.SCALE_ASPECT_FILL else RendererCommon.ScalingType.SCALE_ASPECT_FIT
                      )
                  },
                  modifier = if (fill) Modifier.fillMaxSize() else Modifier
              )
          }
          if (online && problem == null) overlay()
        }
        val message = when (state) {
            LinkState.Connecting -> "Connecting"
            LinkState.Unreachable -> "Can't reach ${link.name}.\nPerch keeps trying."
            LinkState.SignedOut -> "${link.name} has a new code.\nScan it again to watch."
            is LinkState.Online -> if (unavailable) "Camera unavailable. Not recording." else problem
        }
        if (message != null) {
            Box(Modifier.fillMaxSize().background(Color(0xFF191B1A)), contentAlignment = Alignment.Center) {
                Text(message, Modifier.padding(16.dp), color = Color(0xFFCFCFCF), fontSize = 15.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
            }
        }
        // Video has its own layer that cannot be cut, so the corners are painted over it.
        if (corner > 0.dp) Canvas(Modifier.fillMaxSize()) {
            val round = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(corner.toPx()))) }
            clipPath(round, ClipOp.Difference) { drawRect(around) }
        }
    }
}

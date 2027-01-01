package com.perch.cam.ui

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Binder
import android.view.Display
import android.view.SurfaceControlViewHost
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.roundToInt

// The isolated run skips PerchApp's startup work. The normal suite keeps its own runner.
class DriveUiTestRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, name: String, context: Context): Application =
        super.newApplication(cl, Application::class.java.name, context)
}

private class OffscreenOwner : SavedStateRegistryOwner {
    override val lifecycle = LifecycleRegistry(this)
    private val controller = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = controller.savedStateRegistry

    init {
        controller.performRestore(null)
        lifecycle.currentState = Lifecycle.State.RESUMED
    }
}

@androidx.annotation.RequiresApi(30)
internal fun ComposeTestRule.withOffscreenContent(
    context: Context, display: Display, widthPx: Int, heightPx: Int,
    content: @Composable () -> Unit, check: () -> Unit
) {
    val owner = runOnUiThread { OffscreenOwner() }
    val host = runOnUiThread { SurfaceControlViewHost(context, display, Binder()) }
    try {
        runOnUiThread {
            val view = ComposeView(context).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setContent(content)
            }
            host.setView(view, widthPx, heightPx)
        }
        check()
    } finally {
        runOnUiThread {
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            host.release()
        }
    }
}

@SdkSuppress(minSdkVersion = 30)
class DriveActionsInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun driveButtonsFitAtDoubleTextSize() {
        val viewer = mutableStateOf(true)
        val needsAuth = mutableStateOf(false)
        val busy = mutableStateOf(false)
        val clicks = mutableListOf<String>()
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val displays = requireNotNull(target.getSystemService(DisplayManager::class.java))
        val display = requireNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        // Keep the display's pixel density. Android resources and Compose must see the same font scale.
        val context = target.createDisplayContext(display).createConfigurationContext(Configuration().apply {
            fontScale = 2f
            screenWidthDp = 320
            screenHeightDp = 640
        })
        val density = context.resources.displayMetrics.density
        val widthPx = (320 * density).roundToInt()
        val heightPx = (640 * density).roundToInt()
        compose.withOffscreenContent(context, display, widthPx, heightPx, content = {
            Screen {
                DriveActions(
                    viewer = viewer.value,
                    needsAuth = needsAuth.value,
                    busy = busy.value,
                    onSignIn = { clicks.add("sign") },
                    onDisconnect = { clicks.add("disconnect") }
                )
            }
        }) {
            val disconnect = compose.onNodeWithText("Disconnect Drive")
            for (isViewer in listOf(true, false)) {
                compose.runOnIdle {
                    viewer.value = isViewer
                    needsAuth.value = !isViewer
                    busy.value = false
                    clicks.clear()
                }
                val sign = compose.onNodeWithText("Sign in again")
                val first = buttonBounds("Sign in again", context, widthPx)
                val second = buttonBounds("Disconnect Drive", context, widthPx)
                assertTrue("Sign in again=$first Disconnect Drive=$second", first.bottom < second.top)
                sign.assertIsEnabled().performClick()
                disconnect.assertIsEnabled().performClick()
                compose.runOnIdle {
                    assertEquals(listOf("sign", "disconnect"), clicks)
                    busy.value = true
                }
                compose.onNodeWithText("Connecting").assertIsNotEnabled()
                disconnect.assertIsNotEnabled()
            }
            compose.runOnIdle {
                busy.value = false
                needsAuth.value = false
            }
            compose.onNodeWithText("Sign in again").assertDoesNotExist()
            disconnect.assertIsEnabled()
        }
    }

    private fun buttonBounds(label: String, context: Context, widthPx: Int): Rect {
        val button = compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot
        val layouts = mutableListOf<TextLayoutResult>()
        val text = compose.onNodeWithText(label, useUnmergedTree = true)
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> action(layouts) }
        val layout = layouts.single()
        val visible = text.fetchSemanticsNode().boundsInRoot
        val input = layout.layoutInput
        val resources = context.resources
        val density = input.density
        val details = "$label: layout=${layout.size} maxWidth=${input.constraints.maxWidth} " +
            "lines=${layout.lineCount} text=$visible button=$button"
        assertEquals(details, resources.displayMetrics.density, density.density, 0f)
        assertEquals(details, 2f, resources.configuration.fontScale, 0f)
        assertEquals(details, 2f, density.fontScale, 0f)
        // Compose rounds each inset separately, including on fractional-density displays.
        val expectedWidth = widthPx - 2 * with(density) { 16.dp.roundToPx() }
        assertEquals(details, expectedWidth.toFloat(), button.width, 0f)
        assertTrue(details, button.height >= with(density) { 54.dp.roundToPx() })
        // Compose can report the full constraint as paragraph width even for a shorter line.
        assertFalse(details, layout.didOverflowHeight)
        assertEquals(details, label, input.text.text)
        assertTrue(details, layout.lineCount > 0)
        var end = 0
        for (line in 0 until layout.lineCount) {
            val left = layout.getLineLeft(line)
            val right = layout.getLineRight(line)
            val message = "$details line=$line edges=$left..$right"
            assertTrue(message, left >= -1f && right <= layout.size.width + 1f)
            assertFalse(message, layout.isLineEllipsized(line))
            assertEquals(message, end, layout.getLineStart(line))
            end = layout.getLineEnd(line, visibleEnd = false)
        }
        assertEquals(details, label.length, end)
        assertEquals(details, label.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertEquals(details, layout.size.width.toFloat(), visible.width, 0f)
        assertEquals(details, layout.size.height.toFloat(), visible.height, 0f)
        return button
    }
}

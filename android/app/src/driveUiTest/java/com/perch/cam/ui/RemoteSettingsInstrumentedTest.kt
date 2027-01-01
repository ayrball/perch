package com.perch.cam.ui

import android.hardware.display.DisplayManager
import android.view.Display
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.control.RemoteSettings
import com.perch.cam.data.PerchSettings
import com.perch.cam.viewer.CameraClient
import com.perch.cam.viewer.CameraHttpException
import com.perch.cam.viewer.CameraStatus
import com.perch.cam.viewer.LinkState
import com.perch.cam.voice.SavedMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Render the real settings controls with synthetic responses in the isolated UI runner. */
@SdkSuppress(minSdkVersion = 30)
class RemoteSettingsInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val states = MutableStateFlow<LinkState>(LinkState.Connecting)
    private var reads = 0
    private var familyReads = 0
    private var navigations = 0
    private var refuseFamily = false
    private var interruptFamily = false

    private fun online(role: String) = LinkState.Online(
        requireNotNull(CameraStatus.from(mapOf("cameraId" to "cam", "access" to role)))
    )

    private fun show(check: () -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val displays = requireNotNull(target.getSystemService(DisplayManager::class.java))
        val display = requireNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        val session = RemoteSettingsSession(
            states, MutableStateFlow(0L), 0, { true },
            readSettings = {
                reads++
                RemoteSettings(PerchSettings(cameraName = "Private name", greetingEnabled = true))
            },
            writeSettings = { error("Unexpected change") },
            readMessages = { listOf(SavedMessage("hello", "Private greeting", "Hello")) },
            readFamily = {
                familyReads++
                if (refuseFamily) throw CameraHttpException(403)
                if (interruptFamily) {
                    states.value = LinkState.Unreachable
                    throw CancellationException()
                }
                CameraClient.Family(listOf(CameraClient.Grant("code", "Private code", true)), listOf("Private session"))
            },
            revoke = { error("Unexpected revoke") }
        )
        compose.withOffscreenContent(target.createDisplayContext(display), display, 1080, 1920, content = {
            RemoteSettingsContent(session, "Camera", { navigations++ }, { navigations++ }, {}, {})
        }, check = check)
    }

    private fun onlyRemoval() {
        compose.onNodeWithText("Remove this camera").assertIsEnabled()
        for (text in listOf("Camera health", "Recordings", "Private name", "Greeting", "Private greeting",
            "Stored messages", "Family and access history", "Private code", "Private session",
            "Alerts on the camera phone too", "Account", "Could not confirm access.", "Retry list")) {
            compose.onNodeWithText(text).assertDoesNotExist()
        }
    }

    private fun family() {
        compose.onNodeWithText("Family and access history").performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    @Test fun noOwnerLoadBeforeVerificationAndNoPrivateRowsAfterSignOut() = show {
        onlyRemoval()
        compose.runOnIdle { states.value = LinkState.Unreachable }
        onlyRemoval()
        compose.runOnIdle {
            assertEquals(0, reads)
            states.value = online("owner")
        }
        family()
        for (text in listOf("Private name", "Private greeting", "Private code", "Private session")) {
            compose.onNodeWithText(text).assertExists()
        }
        val staleOpen = compose.onNodeWithText("Recordings").fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action!!
        compose.runOnIdle { states.value = LinkState.Unreachable }
        compose.onNodeWithText("Private greeting").assertExists()
        compose.onNodeWithText("Private name").assertIsNotEnabled()
        compose.onNodeWithText("Private code").assertIsNotEnabled()
        compose.runOnIdle { states.value = LinkState.SignedOut }
        onlyRemoval()
        compose.runOnIdle {
            staleOpen()
            assertEquals(0, navigations)
            states.value = online("owner")
        }
        onlyRemoval()
        compose.runOnIdle { assertEquals(1, reads) }
    }

    @Test fun connectionLabelTracksRouteChangesEvenWithIdenticalCameraStatus() = show {
        val local = online("owner")
        compose.runOnIdle { states.value = local.copy(remote = true) }
        compose.onNodeWithText("Remote").assertExists()
        compose.onNodeWithText("Local network").assertDoesNotExist()
        compose.runOnIdle { states.value = local }
        compose.onNodeWithText("Local network").assertExists()
        compose.onNodeWithText("Remote").assertDoesNotExist()
        compose.runOnIdle { states.value = local.copy(remote = true) }
        compose.onNodeWithText("Remote").assertExists()
        compose.runOnIdle { assertEquals(1, reads) }
    }

    @Test fun unknownAccessClearsAnExpandedFamilyList() = show {
        compose.runOnIdle { states.value = online("owner") }
        family()
        compose.onNodeWithText("Private session").assertExists()
        compose.runOnIdle { states.value = online("future-role") }
        onlyRemoval()
    }

    @Test fun interruptedFamilyReadOffersRetryAfterReconnect() = show {
        compose.runOnIdle {
            states.value = online("owner")
            interruptFamily = true
        }
        family()
        val retry = compose.onNodeWithText("Retry list")
        retry.assertIsNotEnabled()
        compose.runOnIdle {
            interruptFamily = false
            states.value = online("owner")
        }
        retry.assertIsEnabled()
        compose.runOnIdle { assertEquals(1, familyReads) }
        retry.performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.onNodeWithText("Private session").assertExists()
        retry.assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, familyReads) }
    }

    @Test fun familyRefusalClearsSettingsWithoutWaitingForStatus() = show {
        compose.runOnIdle { states.value = online("owner") }
        family()
        compose.onNodeWithText("Private code").assertExists()
        family()
        compose.runOnIdle { refuseFamily = true }
        family()
        onlyRemoval()
        compose.runOnIdle { assertEquals(2, familyReads) }
    }
}

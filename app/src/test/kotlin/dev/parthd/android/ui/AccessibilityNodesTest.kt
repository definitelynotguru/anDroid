package dev.parthd.android.ui

import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.chat.Attachment
import dev.parthd.android.chat.AttachmentDraft
import dev.parthd.android.chat.AttachmentStrip
import dev.parthd.android.chat.Composer
import dev.parthd.android.chat.ComposerPrompt
import dev.parthd.android.chat.StatusMode
import dev.parthd.android.chat.sendBlock
import dev.parthd.android.missions.MissionSettingsSheet
import dev.parthd.android.missions.MissionSettingsState
import dev.parthd.android.missions.MissionsScreen
import dev.parthd.android.missions.MissionsState
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/** What TalkBack and UIAutomator read: the platform node the Compose delegate builds, not only the semantics tree. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccessibilityNodesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun accessibilityOn() {
        val manager = compose.activity.getSystemService(AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        shadowOf(manager).setTouchExplorationEnabled(true)
        shadowOf(manager).setEnabledAccessibilityServiceList(listOf(android.accessibilityservice.AccessibilityServiceInfo()))
    }

    @Test
    fun aBlockedSendIsDisabledForTalkBack() {
        val reason = "GLM-5.3 can't read images. Remove them or pick another model."
        compose.setContent {
            FactoryTheme {
                Composer(
                    draft = rememberTextFieldState("What is this?"),
                    prompt = ComposerPrompt.Message,
                    status = StatusMode.Idle,
                    queued = 0,
                    working = false,
                    block = sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, hasAttachments = true, noImages = true),
                    onSend = {},
                    onStop = {},
                    controls = {},
                    rotatePhrases = false,
                    noImagesModel = "GLM-5.3",
                    attachments = { AttachmentStrip(AttachmentDraft(listOf(Attachment.Image("a", byteArrayOf(), 1, 1, byteArrayOf()))), "GLM-5.3") {} },
                    hasAttachments = true,
                )
            }
        }
        val send = hasContentDescription("Send") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, reason)
        compose.onNode(send).assertIsNotEnabled()
        compose.onNode(send, useUnmergedTree = true).assertIsNotEnabled()
        val info = nodeInfo(compose.onNode(send).fetchSemanticsNode().id)
        assertEquals(reason, info.stateDescription?.toString())
        assertEquals(false, info.isEnabled)
        assertEquals(false, info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
    }

    /**
     * Android reads a radio button's state from checked, as its own RadioButton does, so selected
     * stays false. Compose drops the click action from the checked one, since picking it again does nothing.
     */
    @Test
    fun theSelectedReasoningSegmentIsACheckedRadioButton() {
        val models = listOf(ModelInfo("m1", NonBlankString("Model One"), NonBlankString("One"), "anthropic", listOf("low", "medium", "high"), "high"))
        val settings = MissionSettings(workerModel = NonBlankString("m1"), workerReasoningEffort = "high", validationWorkerModel = NonBlankString("m1"), validationWorkerReasoningEffort = "low")
        compose.setContent { FactoryTheme { MissionSettingsSheet(true, MissionSettingsState(settings, fromSession = true), models, {}, {}) } }
        val high = nodeInfo(compose.onAllNodesWithText("High")[0].fetchSemanticsNode().id)
        val low = nodeInfo(compose.onAllNodesWithText("Low")[0].fetchSemanticsNode().id)
        assertEquals(listOf(true, true, false), listOf(high.isCheckable, high.isChecked, high.isClickable))
        assertEquals(listOf(true, false, true), listOf(low.isCheckable, low.isChecked, low.isClickable))
    }

    @Test
    fun theMissionFiltersAreOneRadioGroup() {
        compose.setContent { FactoryTheme { MissionsScreen(MissionsState.Loaded(emptyList()), onBack = {}, onMission = {}, onNewMission = {}, canStart = true) } }
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup), useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithText("All").assertIsSelected()
        compose.onNodeWithText("Running").assertIsNotSelected()
        compose.onNodeWithText("Running").performClick()
        compose.onNodeWithText("Running").assertIsSelected()
        compose.onNodeWithText("All").assertIsNotSelected()
    }

    private fun nodeInfo(id: Int): AccessibilityNodeInfo {
        val view = composeView(compose.activity.window.decorView) ?: error("no AndroidComposeView")
        return view.accessibilityNodeProvider.createAccessibilityNodeInfo(id) ?: error("no node $id")
    }

    private fun composeView(view: View): View? {
        if (view.javaClass.simpleName == "AndroidComposeView") return view
        if (view is ViewGroup) for (i in 0 until view.childCount) composeView(view.getChildAt(i))?.let { return it }
        return null
    }
}

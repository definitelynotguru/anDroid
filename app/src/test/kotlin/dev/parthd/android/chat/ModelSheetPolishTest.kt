package dev.parthd.android.chat

import dev.parthd.android.MachineId

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The model sheet's superseded prompt, pinned search, and Custom tag. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h800dp")
class ModelSheetPolishTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    private val sonnet55 = ModelInfo("claude-sonnet-5-5", NonBlankString("Sonnet 5.5"), NonBlankString("Sonnet 5.5"), "anthropic", tokenMultiplier = 0.8)
    private val opus55 = ModelInfo("claude-opus-5-5", NonBlankString("Opus 5.5"), NonBlankString("Opus 5.5"), "anthropic", tokenMultiplier = 1.6)
    private val opus5 = ModelInfo("claude-opus-5", NonBlankString("Opus 5"), NonBlankString("Opus 5"), "anthropic", tokenMultiplier = 2.0)
    private val gmi = ModelInfo("custom:GLM-5.3-Flash-[GMI-Cloud]-0", NonBlankString("GLM-5.3-Flash [GMI Cloud]"), modelProvider = "generic-chat-completion-api", isCustom = true)

    private fun sheet(models: List<ModelInfo>, picks: MutableList<String>) = compose.setContent {
        FactoryTheme {
            Column {
                PickerContent(
                    picker = ComposerPicker.Model,
                    settings = SessionSettings(sonnet55.id, "high"),
                    models = models,
                    skills = emptyList(),
                    mcpServers = emptyList(),
                    onModel = { picks += "pick ${it.id}" },
                    onAutonomy = {},
                    onMode = {},
                    onKeepLegacy = { picks += "keep ${it.id}" },
                )
            }
        }
    }

    @Test
    fun cancelOnTheSupersededPromptReturnsToTheListAndKeepsTheModel() {
        val picks = mutableListOf<String>()
        sheet(listOf(sonnet55, opus55, opus5), picks)
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
        compose.onNodeWithText("This model is no longer the latest version").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0, compose.onAllNodesWithText("This model is no longer the latest version").fetchSemanticsNodes().size)
        compose.onNodeWithText("Search Models").assertIsDisplayed()
        compose.onNodeWithText("Opus 5").assertIsDisplayed()
        assertEquals(emptyList<String>(), picks)
    }

    @Test
    fun cancelStaysReachableOnASupersededPromptTallerThanTheSheet() {
        val long = "Opus 5" + " with a very long name".repeat(40)
        val tall = opus5.copy(displayName = NonBlankString(long), shortDisplayName = NonBlankString(long))
        val picks = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                Column(Modifier.heightIn(max = 300.dp)) {
                    PickerContent(ComposerPicker.Model, SessionSettings(sonnet55.id, "high"), listOf(sonnet55, opus55, tall), emptyList(), emptyList(), { picks += "pick ${it.id}" }, {}, {}, onKeepLegacy = { picks += "keep ${it.id}" })
                }
            }
        }
        compose.onNodeWithText("Show legacy models (1)").performScrollTo().performClick()
        compose.onNodeWithText(long).performScrollTo().performClick()
        compose.onNodeWithText("This model is no longer the latest version").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(0, compose.onAllNodesWithText("This model is no longer the latest version").fetchSemanticsNodes().size)
        assertEquals(emptyList<String>(), picks)
    }

    @Test
    fun backOnTheSupersededPromptReturnsToTheList() {
        val picks = mutableListOf<String>()
        sheet(listOf(sonnet55, opus55, opus5), picks)
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
        compose.onNodeWithText("This model is no longer the latest version").assertIsDisplayed()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("This model is no longer the latest version").fetchSemanticsNodes().size)
        compose.onNodeWithText("Search Models").assertIsDisplayed()
        assertEquals(emptyList<String>(), picks)
    }

    @Test
    fun aCustomModelShowsACustomTagWhereTheMultiplierWouldBe() {
        sheet(listOf(sonnet55, gmi), mutableListOf())
        compose.onNodeWithText("Custom models").assertIsDisplayed()
        compose.onNodeWithText("GLM-5.3-Flash [GMI Cloud]").assertIsDisplayed()
        compose.onNodeWithText("Custom").assertIsDisplayed()
        compose.onNodeWithText("0.8x").assertIsDisplayed()
        assertEquals(1, compose.onAllNodesWithText("Custom").fetchSemanticsNodes().size)
    }

    @Test
    fun aCustomModelWithAMultiplierShowsTheMultiplierInstead() {
        sheet(listOf(sonnet55, gmi.copy(tokenMultiplier = 1.5)), mutableListOf())
        compose.onNodeWithText("1.5x").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Custom").fetchSemanticsNodes().size)
    }

    @Test
    fun searchStaysInViewWhenTheSheetOpensOnAModelAtTheEnd() {
        // Thirty Anthropic rows, then the current model alone in Other, the last group.
        val rows = (1..30).joinToString(",") { """{"id":"a$it","displayName":"Alpha $it","modelProvider":"anthropic","tokenMultiplier":1}""" }
        val models = """{"models":[$rows,{"id":"m1","displayName":"Model One","modelProvider":"elsewhere","tokenMultiplier":1}]}"""
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.list_models" to models))
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        cleanups += { chat.close() }
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        runBlocking { chat.models.await { it.size == 31 } }
        compose.setContent { FactoryTheme { ChatScreen(chat, "Title", onBack = {}) } }
        compose.onNodeWithText("Model One").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Search Models").assertIsDisplayed()
        compose.onAllNodesWithText("Model One")[1].assertIsDisplayed()
    }
}

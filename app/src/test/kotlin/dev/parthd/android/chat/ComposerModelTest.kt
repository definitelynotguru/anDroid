package dev.parthd.android.chat

import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ComposerModelTest {
    private val anthropic = listOf("low", "medium", "high", "xhigh", "max")
    private val openAi = listOf("off", "low", "medium", "high")
    private val optional = listOf("none", "low", "high")

    @Test
    fun theMeterCyclesThroughTheModelsEffortsAndWraps() {
        assertEquals("medium", nextEffort("low", anthropic))
        assertEquals("low", nextEffort("max", anthropic))
        assertEquals("low", nextEffort("unknown", anthropic))
        assertEquals(listOf("none", "low", "high"), effortCycle(optional))
        assertEquals("none", nextEffort("high", optional))
        assertNull(nextEffort("none", listOf("none")))
        assertNull(nextEffort("high", emptyList()))
    }

    @Test
    fun theMeterMapsEffortsToDesktopsBars() {
        assertEquals(Meter(3, 5), reasoningMeter("high", anthropic))
        assertEquals(Meter(1, 5), reasoningMeter("low", anthropic))
        // A leading off is zero bars, so it takes no bar of its own.
        assertEquals(Meter(0, 3), reasoningMeter("off", openAi))
        assertEquals(Meter(3, 3), reasoningMeter("high", openAi))
        // None is not a bar either, but it does not hide a bar the way off does.
        assertEquals(Meter(0, 2), reasoningMeter("none", optional))
        assertEquals(Meter(2, 2), reasoningMeter("high", optional))
        assertEquals(Meter(0, 1), reasoningMeter("none", listOf("none")))
        assertEquals(Meter(0, 1), reasoningMeter("off", listOf("off")))
        assertNull(reasoningMeter("high", emptyList()))
        assertEquals("none", shownEffort("high", listOf("none")))
        assertEquals("high", shownEffort("high", anthropic))
    }

    @Test
    fun autonomyCyclesTheAvailableLevelsAndShowsZeroToThreeBars() {
        assertEquals("medium", nextAutonomy("low", emptyList()))
        assertEquals("off", nextAutonomy("high", emptyList()))
        assertEquals("high", nextAutonomy("medium", listOf("medium", "high")))
        assertEquals("medium", nextAutonomy("high", listOf("medium", "high")))
        assertEquals("medium", nextAutonomy(null, listOf("medium", "high")))
        assertEquals(listOf(0, 1, 2, 3), AUTONOMY_LEVELS.map(::autonomyBars))
    }

    private fun model(id: String, provider: String?, kind: String? = null, custom: Boolean = false, short: String? = null) =
        ModelInfo(id, NonBlankString(id.uppercase()), shortDisplayName = NonBlankString.of(short), modelProvider = provider, kind = kind, isCustom = custom)

    @Test
    fun modelsGroupAsOnDesktop() {
        val models = listOf(
            model("claude-sonnet-5", "anthropic"),
            model("gpt-6.1-sol", "openai"),
            model("droid-auto", "factory", kind = "router"),
            model("grok-5", "xai"),
            model("glm-5.3", "factory"),
            model("my-llama", "generic-chat-completion-api", custom = true),
            model("mystery", null),
            model("claude-opus-5-5", "anthropic"),
        )
        val groups = groupModels(models)
        assertEquals(listOf("droid-auto", "claude-opus-5-5", "gpt-6.1-sol", "glm-5.3"), groups.top.map { it.id })
        assertEquals(
            listOf(ProviderGroup.Anthropic to listOf("claude-sonnet-5"), ProviderGroup.XAI to listOf("grok-5"), ProviderGroup.Other to listOf("mystery")),
            groups.providers.map { (group, inGroup) -> group to inGroup.map { it.id } },
        )
        assertEquals(listOf("my-llama"), groups.custom.map { it.id })
        assertEquals(models.size, groups.all.size)
    }

    private fun priced(id: String, multiplier: Double?, provider: String = "anthropic") =
        ModelInfo(id, NonBlankString(id.uppercase()), modelProvider = provider, tokenMultiplier = multiplier)

    @Test
    fun aCustomModelStaysCustomEvenWithALegacyId() {
        assertEquals(emptyList<ModelInfo>(), groupModels(emptyList()).all)
        val custom = ModelInfo("claude-opus-5", NonBlankString("My Opus"), isCustom = true)
        val groups = groupModels(listOf(priced("claude-opus-5-5", 1.6), custom))
        assertEquals(listOf(custom), groups.custom)
        assertEquals(emptyList<ModelInfo>(), groups.legacy)
    }

    @Test
    fun aRowNamesItsMultiplierAsDesktopDoes() {
        assertEquals("0.8x 50% off", multiplierText(ModelInfo("gemini-4-argon", NonBlankString("Argon"), tokenMultiplier = 0.8, promoLabel = NonBlankString("50% off"))))
        assertEquals("0.8x", multiplierText(FrameCodec.json.decodeFromString(ModelInfo.serializer(), """{"id":"gemini-4-argon","displayName":"Argon","tokenMultiplier":0.8,"promoLabel":" "}""")))
        assertEquals("2x", multiplierText(priced("claude-opus-5", 2.0)))
        assertEquals("1.6x", multiplierText(priced("claude-opus-5-5", 1.6)))
        assertEquals("0.25x", multiplierText(priced("glm-5.3-flash", 0.25)))
        assertEquals("12x", multiplierText(priced("gpt-5.5-pro", 12.0)))
        assertNull(multiplierText(priced("my-llama", null)))
        assertNull(multiplierText(ModelInfo("auto", NonBlankString("Auto"), modelProvider = "factory", kind = "router", tokenMultiplier = 1.0)))
    }

    @Test
    fun aReplacedGenerationAndItsVariantsGroupAsLegacyAtTheEnd() {
        val models = listOf(
            priced("claude-opus-5-5", 1.6),
            priced("claude-opus-5", 2.0),
            priced("claude-opus-5-fast", 12.0),
            priced("claude-sonnet-5-5", 0.8),
            priced("my-llama", null, provider = "generic-chat-completion-api").copy(isCustom = true),
        )
        val groups = groupModels(models)
        assertEquals(listOf("claude-opus-5", "claude-opus-5-fast"), groups.legacy.map { it.id })
        assertEquals(listOf("claude-sonnet-5-5"), groups.providers.flatMap { it.second }.map { it.id })
        assertEquals(listOf("claude-opus-5-5"), groups.top.map { it.id })
        assertEquals("claude-opus-5-5", groups.replacements.getValue("claude-opus-5").id)
        assertEquals("claude-opus-5-5", groups.replacements.getValue("claude-opus-5-fast").id)
        assertEquals(models.toSet(), groups.all.toSet())
        assertEquals(models.size, groups.all.size)
    }

    @Test
    fun aReplacementAboveFiveTimesTheBaseRateDoesNotCount() {
        val pricey = groupModels(listOf(priced("gpt-6.1-sol", 6.0, "openai"), priced("gpt-5.5-pro", 12.0, "openai")))
        assertEquals(emptyList<ModelInfo>(), pricey.legacy)
        val cheaper = groupModels(listOf(priced("gpt-6.1-sol", 6.0, "openai"), priced("gpt-6-sol", 5.0, "openai"), priced("gpt-5.5-pro", 12.0, "openai")))
        assertEquals(listOf("gpt-5.5-pro"), cheaper.legacy.map { it.id })
        assertEquals("gpt-6-sol", cheaper.replacements.getValue("gpt-5.5-pro").id)
    }

    @Test
    fun onlyAnAvailableNewerGenerationMakesAModelLegacy() {
        // The newest generation missing from the list, the next newer one replaces it.
        val skipped = groupModels(listOf(priced("claude-opus-5", 2.0), priced("claude-opus-4-8", 2.0)))
        assertEquals(listOf("claude-opus-4-8"), skipped.legacy.map { it.id })
        assertEquals("claude-opus-5", skipped.replacements.getValue("claude-opus-4-8").id)
        val unpriced = groupModels(listOf(priced("claude-opus-5-5", null), priced("claude-opus-5", 2.0), priced("claude-opus-4-8", 2.0)))
        assertEquals(listOf("claude-opus-4-8"), unpriced.legacy.map { it.id })
        assertEquals("claude-opus-5", unpriced.replacements.getValue("claude-opus-4-8").id)
        // Newest of its family, alone in its family, in no family, or replaced by a model without a price.
        val none = groupModels(
            listOf(priced("claude-opus-5-5", 1.6), priced("gpt-6-astra", 3.0, "openai"), priced("gemini-4-argon", 0.8, "google"), priced("grok-4.7", null, "xai"), priced("grok-4.6", 1.0, "xai")),
        )
        assertEquals(emptyList<ModelInfo>(), none.legacy)
    }

    @Test
    fun searchMatchesEveryWordAgainstNamesAndIdIgnoringPunctuation() {
        val opus = model("claude-opus-5-5", "anthropic", short = "Opus 5.5")
        assertTrue(matchesModel("", opus))
        assertTrue(matchesModel("opus 55", opus))
        assertTrue(matchesModel("  CLAUDE   5.5 ", opus))
        assertTrue(matchesModel("claude-opus", opus))
        assertFalse(matchesModel("opus sonnet", opus))
        assertTrue(matchesModel("flash", ModelInfo("glm-5.3-flash", NonBlankString("GLM-5.3-Flash"), modelProvider = "factory")))
        // Desktop searches the variant badge too, which a router names its variant with.
        assertTrue(matchesModel("flash", ModelInfo("glm-auto", NonBlankString("GLM Auto"), modelProvider = "factory", kind = "router", variantBadge = NonBlankString("Flash"))))
    }

    @Test
    fun theModelChipNamesTheModelAndCleansUpACustomIdItCannotFind() {
        val custom = ModelInfo("custom:MiMo-V2.5-Pro---OpenGateWay-Go-12", NonBlankString("MiMo V2.5 Pro"), isCustom = true)
        assertEquals("MiMo V2.5 Pro", modelLabel(custom.id, listOf(custom)))
        assertEquals("Opus 5.5", modelLabel("claude-opus-5-5", listOf(model("claude-opus-5-5", "anthropic", short = "Opus 5.5"))))
        assertEquals("MiMo-V2.5-Pro---OpenGateWay-Go-12", modelLabel(custom.id, emptyList()))
        assertEquals("My Llama", modelLabel("custom:My Llama", emptyList()))
        assertEquals("custom:", modelLabel("custom:", emptyList()))
        assertEquals("Real", modelLabel("x", listOf(FrameCodec.json.decodeFromString(ModelInfo.serializer(), """{"id":"x","displayName":"Real","shortDisplayName":""}"""))))
        assertEquals("x", modelLabel("x", listOf(FrameCodec.json.decodeFromString(ModelInfo.serializer(), """{"id":"x","displayName":" ","shortDisplayName":""}"""))))
        assertEquals("claude-opus-5-5", modelLabel("claude-opus-5-5", emptyList()))
        assertEquals("GLM Auto (Flash)", modelRowLabel(ModelInfo("glm-auto", NonBlankString("GLM Auto"), modelProvider = "factory", kind = "router", variantBadge = NonBlankString("Flash"))))
        assertEquals("GLM-5.3", modelRowLabel(ModelInfo("glm-5.3", NonBlankString("GLM-5.3"), modelProvider = "factory", variantBadge = NonBlankString("Flash"))))
        assertEquals("GLM Auto", modelRowLabel(FrameCodec.json.decodeFromString(ModelInfo.serializer(), """{"id":"glm-auto","displayName":"GLM Auto","modelProvider":"factory","kind":"router","variantBadge":" "}""")))
        assertEquals("x", modelRowLabel(FrameCodec.json.decodeFromString(ModelInfo.serializer(), """{"id":"x","displayName":" "}""")))
    }

    @Test
    fun theStatusLineFollowsTheWorkingState() {
        assertEquals(StatusMode.Idle, statusMode(SessionState.IDLE, waitingOnUser = false))
        assertEquals(StatusMode.Pondering, statusMode("thinking", false))
        assertEquals(StatusMode.Pondering, statusMode("executing_tool", false))
        assertEquals(StatusMode.Responding, statusMode("streaming_assistant_message", false))
        assertEquals(StatusMode.Compacting, statusMode("compacting_conversation", false))
        assertEquals(StatusMode.Waiting, statusMode("waiting_for_tool_confirmation", false))
        assertEquals(StatusMode.Waiting, statusMode("thinking", waitingOnUser = true))
    }

    @Test
    fun thePhraseRotationNeverRepeatsThePhraseOnScreen() {
        val random = Random(7)
        var current = 0
        repeat(200) {
            val next = nextPhrase(3, current, random)
            assertTrue(next != current && next in 0..2)
            current = next
        }
        assertEquals(0, nextPhrase(1, 0, random))
    }

    @Test
    fun thePlaceholderFollowsWhatTheSessionNeeds() {
        assertEquals(ComposerPrompt.WaitingForSession, composerPrompt(ready = false, empty = true, working = false, pendingPermission = true, pendingQuestion = false))
        assertEquals(ComposerPrompt.SelectOption, composerPrompt(ready = true, empty = false, working = true, pendingPermission = true, pendingQuestion = true))
        assertEquals(ComposerPrompt.Questionnaire, composerPrompt(ready = true, empty = false, working = true, pendingPermission = false, pendingQuestion = true))
        assertEquals(ComposerPrompt.FollowUp, composerPrompt(ready = true, empty = false, working = true, pendingPermission = false, pendingQuestion = false))
        assertEquals(ComposerPrompt.NewSession, composerPrompt(ready = true, empty = true, working = false, pendingPermission = false, pendingQuestion = false))
        assertEquals(ComposerPrompt.Message, composerPrompt(ready = true, empty = false, working = false, pendingPermission = false, pendingQuestion = false))
    }

    @Test
    fun sendSaysWhyItCannotSend() {
        assertEquals(SendBlock.NotReady, sendBlock(ready = false, hasText = true, pendingPermission = false, pendingQuestion = false))
        assertEquals(SendBlock.PendingPermission, sendBlock(ready = true, hasText = true, pendingPermission = true, pendingQuestion = false))
        assertEquals(SendBlock.PendingQuestion, sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = true))
        assertEquals(SendBlock.Empty, sendBlock(ready = true, hasText = false, pendingPermission = false, pendingQuestion = false))
        assertNull(sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false))
    }

    @Test
    fun aPendingPermissionWinsOverAPendingQuestion() {
        for (hasText in listOf(true, false)) {
            assertEquals(ComposerPrompt.SelectOption, composerPrompt(ready = true, empty = !hasText, working = false, pendingPermission = true, pendingQuestion = true))
            assertEquals(SendBlock.PendingPermission, sendBlock(ready = true, hasText = hasText, pendingPermission = true, pendingQuestion = true))
        }
    }

    private fun mcp(vararg statuses: String) = statuses.mapIndexed { i, status -> SessionEvent.McpServer("server$i", status) }

    @Test
    fun theMcpChipCountsConnectedServersAndFlagsAnyFailure() {
        assertEquals(0, mcpConnected(mcp()))
        assertFalse(mcpFailed(mcp()))
        assertEquals(0, mcpConnected(mcp("connecting", "connecting")))
        assertFalse(mcpFailed(mcp("connecting", "connecting")))
        assertEquals(1, mcpConnected(mcp("connected", "failed", "connecting")))
        assertTrue(mcpFailed(mcp("connected", "failed", "connecting")))
        assertEquals(3, mcpConnected(mcp("connected", "connected", "connected")))
        assertFalse(mcpFailed(mcp("connected", "connected", "connected")))
    }

}

package dev.parthd.android.chat

import dev.parthd.android.MachineId
import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.speech.RecognizerIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows.shadowOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.ui.theme.FactoryTheme
import org.robolectric.annotation.Config
import dev.parthd.protocol.ContextBreakdown
import dev.parthd.protocol.ContextCategory
import dev.parthd.protocol.CustomCommand
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SkillInfo
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

// Native graphics, so text has its real width.
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerChipsTest {
    @get:Rule val compose = createComposeRule()

    private val models = listOf(ModelInfo("claude-opus-5-5", NonBlankString("Claude Opus 5.5"), NonBlankString("Opus 5.5"), "anthropic", listOf("low", "medium", "high"), "high"))
    private val settings = SessionSettings("claude-opus-5-5", "high", interactionMode = "spec", autonomyLevel = "medium")

    @Test
    fun theAutonomyChipKeepsDesktopsLabelAndNamesTheLevelOnItsBars() {
        compose.setContent { FactoryTheme { Row { SettingsChips(settings.copy(autonomyLevel = "off"), models, {}, {}, {}) } } }
        compose.onNodeWithText("Autonomy").assertIsDisplayed()
        compose.onNodeWithContentDescription("Autonomy: Off (All actions require approval)").assertIsDisplayed()
    }

    private fun skillSheet(skills: List<SkillInfo>) = compose.setContent {
        FactoryTheme {
            Column { PickerContent(ComposerPicker.Skills, settings, models, skills, emptyList(), {}, {}, {}) }
        }
    }

    @Test
    fun tappingASkillOpensItsDetails() {
        skillSheet(listOf(SkillInfo("review", NonBlankString("Reviews a diff"), location = NonBlankString("project"), filePath = NonBlankString("/repo/.factory/skills/review/SKILL.md")), SkillInfo("commit")))
        assertEquals(0, compose.onAllNodesWithText("Project").fetchSemanticsNodes().size)
        compose.onNodeWithText("review").performClick()
        compose.onNodeWithText("Project").assertIsDisplayed()
        compose.onNodeWithText("/repo/.factory/skills/review/SKILL.md").assertIsDisplayed()
        compose.onNodeWithText("No detailed documentation available for this skill.").assertIsDisplayed()
        compose.onNodeWithText("review").performClick()
        assertEquals(0, compose.onAllNodesWithText("Project").fetchSemanticsNodes().size)
    }

    private val sonnet55 = ModelInfo("claude-sonnet-5-5", NonBlankString("Sonnet 5.5"), NonBlankString("Sonnet 5.5"), "anthropic", tokenMultiplier = 0.8)
    private val opus55 = ModelInfo("claude-opus-5-5", NonBlankString("Opus 5.5"), NonBlankString("Opus 5.5"), "anthropic", tokenMultiplier = 1.6)
    private val opus5 = ModelInfo("claude-opus-5", NonBlankString("Opus 5"), NonBlankString("Opus 5"), "anthropic", tokenMultiplier = 2.0)
    private val argon = ModelInfo("gemini-4-argon", NonBlankString("Gemini 4 Argon"), NonBlankString("Gemini 4 Argon"), "google", isNew = true, tokenMultiplier = 0.8, promoLabel = NonBlankString("50% off"))

    private fun modelSheet(current: String, kept: List<String> = emptyList(), picks: MutableList<String>) = compose.setContent {
        FactoryTheme {
            Column {
                PickerContent(
                    picker = ComposerPicker.Model,
                    settings = SessionSettings(current, "high"),
                    models = listOf(sonnet55, opus55, opus5, argon),
                    skills = emptyList(),
                    mcpServers = emptyList(),
                    onModel = { picks += "pick ${it.id}" },
                    onAutonomy = {},
                    onMode = {},
                    legacyOverrides = kept,
                    onKeepLegacy = { picks += "keep ${it.id}" },
                )
            }
        }
    }

    @Test
    fun aRowShowsTheNewBadgeAndItsMultiplier() {
        modelSheet(sonnet55.id, picks = mutableListOf())
        compose.onNodeWithText("NEW").assertIsDisplayed()
        compose.onNodeWithText("0.8x 50% off").assertIsDisplayed()
        compose.onNodeWithText("1.6x").assertIsDisplayed()
        assertEquals(1, compose.onAllNodesWithText("NEW").fetchSemanticsNodes().size)
    }

    @Test
    fun legacyModelsWaitInACollapsedGroupAtTheEnd() {
        modelSheet(sonnet55.id, picks = mutableListOf())
        compose.onNodeWithText("Legacy").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Opus 5").fetchSemanticsNodes().size)
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").assertIsDisplayed()
        compose.onNodeWithText("Hide legacy models").performClick()
        assertEquals(0, compose.onAllNodesWithText("Opus 5").fetchSemanticsNodes().size)
    }

    @Test
    fun theLegacyGroupStartsOpenWhenTheCurrentModelIsInIt() {
        modelSheet(opus5.id, picks = mutableListOf())
        compose.onNodeWithText("Opus 5").assertIsDisplayed()
        compose.onNodeWithText("Hide legacy models").assertIsDisplayed()
    }

    private fun openLegacyConfirmation(picks: MutableList<String>, kept: List<String> = emptyList()) {
        modelSheet(sonnet55.id, kept, picks)
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
    }

    @Test
    fun switchingToTheLatestPicksTheReplacement() {
        val picks = mutableListOf<String>()
        openLegacyConfirmation(picks)
        compose.onNodeWithText("This model is no longer the latest version").assertIsDisplayed()
        compose.onNodeWithText(
            "Opus 5 has been superseded by a newer version. You can keep using it, or switch now to get the latest improvements.",
        ).assertIsDisplayed()
        assertEquals(emptyList<String>(), picks)
        compose.onNodeWithText("Switch to latest (Opus 5.5)").performClick()
        assertEquals(listOf("pick claude-opus-5-5"), picks)
    }

    @Test
    fun keepingTheLegacyModelPicksIt() {
        val picks = mutableListOf<String>()
        openLegacyConfirmation(picks)
        compose.onNodeWithText("Keep using legacy").performClick()
        assertEquals(listOf("keep claude-opus-5"), picks)
    }

    @Test
    fun aKeptLegacyModelIsPickedWithoutAsking() {
        val picks = mutableListOf<String>()
        openLegacyConfirmation(picks, kept = listOf(opus5.id))
        assertEquals(0, compose.onAllNodesWithText("This model is no longer the latest version").fetchSemanticsNodes().size)
        assertEquals(listOf("pick claude-opus-5"), picks)
    }

    @Test
    fun theConfirmationGivesWayWhenItsModelLeavesTheList() {
        var listed by mutableStateOf(listOf(sonnet55, opus55, opus5, argon))
        compose.setContent {
            FactoryTheme {
                Column {
                    PickerContent(
                        picker = ComposerPicker.Model,
                        settings = SessionSettings(sonnet55.id, "high"),
                        models = listed,
                        skills = emptyList(),
                        mcpServers = emptyList(),
                        onModel = {},
                        onAutonomy = {},
                        onMode = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
        compose.onNodeWithText("Keep using legacy").assertIsDisplayed()
        listed = listOf(sonnet55, opus55, argon)
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Keep using legacy").fetchSemanticsNodes().size)
        compose.onNodeWithText("Opus 5.5").assertIsDisplayed()
    }

    @Test
    fun aModelOnlySkillIsExplained() {
        skillSheet(listOf(SkillInfo("review", userInvocable = false)))
        compose.onNodeWithText("Model only").assertIsDisplayed()
        compose.onNodeWithText("Droid uses Model only skills on its own. You cannot run them as a command.").assertIsDisplayed()
    }

    private val greet = CustomCommand("greet", "Say hi", NonBlankString("<name>"))

    private fun slashMenu(
        text: String,
        commands: List<CustomCommand>? = listOf(greet),
        skills: List<SkillInfo>? = listOf(SkillInfo("review", NonBlankString("Reviews a diff"))),
        notice: SlashNotice? = null,
    ): TextFieldState {
        val draft = TextFieldState(text)
        compose.setContent { FactoryTheme { Column { SlashMenu(draft, commands, skills, notice) } } }
        return draft
    }

    @Test
    fun aSlashOpensTheMenuInDesktopsGroups() {
        slashMenu("/")
        listOf("Built-in commands", "/compress", "/compact", "Alias for /compress", "/context", "/rename", "/fork", "Custom commands", "/greet", "Say hi • <name>", "Skills", "/review", "Reviews a diff")
            .forEach {
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(it))
                compose.onNodeWithText(it).assertIsDisplayed()
            }
    }

    @Test
    fun theMenuNarrowsToTheQuery() {
        slashMenu("/gr")
        compose.onNodeWithText("/greet").assertIsDisplayed()
        compose.onNodeWithText("Custom commands").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("/compress").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Built-in commands").fetchSemanticsNodes().size)
    }

    @Test
    fun aPickInsertsTheCommandAndClosesTheMenu() {
        val draft = slashMenu("/gr")
        compose.onNodeWithText("/greet").performClick()
        compose.waitForIdle()
        assertEquals("/greet ", draft.text.toString())
        assertEquals(TextRange(7), draft.selection)
        assertEquals(0, compose.onAllNodesWithText("Custom commands").fetchSemanticsNodes().size)
    }

    @Test
    fun aQueryThatMatchesNothingSaysSo() {
        slashMenu("/zzz")
        compose.onNodeWithText("No commands found").assertIsDisplayed()
    }

    @Test
    fun theBuiltInsShowWhileTheCommandsLoad() {
        slashMenu("/", commands = null, skills = null)
        compose.onNodeWithText("Loading commands...").assertIsDisplayed()
        compose.onNodeWithText("/compress").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No commands found").fetchSemanticsNodes().size)
    }

    @Test
    fun aSlashInsideASentenceOpensNothing() {
        slashMenu("see /greet")
        assertEquals(0, compose.onAllNodesWithText("/greet").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Custom commands").fetchSemanticsNodes().size)
    }

    @Test
    fun aNoticeTakesTheMenusPlace() {
        slashMenu("/rename", notice = SlashNotice.NeedsTitle)
        compose.onNodeWithText("Add a title, for example /rename My Title").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Built-in commands").fetchSemanticsNodes().size)
    }

    @Test
    fun aDoneCompressSaysHowManyMessagesWent() {
        slashMenu("", notice = SlashNotice.Compressed(10))
        compose.onNodeWithText("Compressed 10 messages.").assertIsDisplayed()
    }

    private fun mentionMenu(text: String, matches: FileMatches?, queries: MutableList<String?> = mutableListOf()): TextFieldState {
        val draft = TextFieldState(text)
        compose.setContent { FactoryTheme { Column { MentionMenu(draft, matches, onQuery = { queries += it }) } } }
        return draft
    }

    @Test
    fun anAtAsksForItsQueryAndListsTheMatches() {
        val queries = mutableListOf<String?>()
        mentionMenu("see @hel", FileMatches("hel", listOf("src/hello.kt", "src/help/"), searching = false), queries)
        compose.waitForIdle()
        assertEquals("hel", queries.last())
        compose.onNodeWithText("src/hello.kt").assertIsDisplayed()
        compose.onNodeWithText("src/help/").assertIsDisplayed()
    }

    @Test
    fun aPickReplacesTheMentionAndClosesTheList() {
        val draft = mentionMenu("see @hel now", FileMatches("hel", listOf("src/hello.kt", "src/help/"), searching = false))
        draft.edit { placeCursorBeforeCharAt(8) }
        compose.waitForIdle()
        compose.onNodeWithText("src/hello.kt").performClick()
        compose.waitForIdle()
        assertEquals("see @src/hello.kt now", draft.text.toString())
        assertEquals(TextRange(18), draft.selection)
        assertEquals(0, compose.onAllNodesWithText("src/help/").fetchSemanticsNodes().size)
    }

    @Test
    fun aSearchInFlightSaysSo() {
        mentionMenu("@hel", FileMatches("hel", emptyList(), searching = true))
        compose.onNodeWithText("Searching files").assertIsDisplayed()
    }

    @Test
    fun matchesForAnOlderQueryWaitForTheNewOne() {
        mentionMenu("@hel", FileMatches("he", listOf("docs/ship.md"), searching = false))
        compose.onNodeWithText("Searching files").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No files found").fetchSemanticsNodes().size)
        // The older rows stay under the line so the list does not blink on each keystroke.
        compose.onNodeWithText("docs/ship.md").assertIsDisplayed()
    }

    @Test
    fun aPickFromTheCarriedRowsInsertsThatRow() {
        val draft = mentionMenu("@hel", FileMatches("he", listOf("docs/ship.md"), searching = false))
        compose.waitForIdle()
        compose.onNodeWithText("docs/ship.md").performClick()
        compose.waitForIdle()
        assertEquals("@docs/ship.md ", draft.text.toString())
    }

    @Test
    fun aRangedSelectionInAMentionOpensNoList() {
        val queries = mutableListOf<String?>()
        val draft = mentionMenu("see @hel", FileMatches("hel", listOf("src/hello.kt"), searching = false), queries)
        draft.edit { selection = TextRange(5, 8) }
        compose.waitForIdle()
        assertEquals(null, queries.last())
        assertEquals(0, compose.onAllNodesWithText("src/hello.kt").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Searching files").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("No files found").fetchSemanticsNodes().size)
    }

    @Test
    fun aMentionThatMatchesNothingSaysSo() {
        mentionMenu("@zzzz", FileMatches("zzzz", emptyList(), searching = false))
        compose.onNodeWithText("No files found").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Searching files").fetchSemanticsNodes().size)
    }

    @Test
    fun aSlashAndAMentionInOneDraftShowOnlyTheMenuForTheCursor() {
        val draft = TextFieldState("/greet @he")
        compose.setContent {
            FactoryTheme {
                Column {
                    SlashMenu(draft, listOf(greet), emptyList())
                    MentionMenu(draft, FileMatches("he", listOf("src/hello.kt"), searching = false), onQuery = {})
                }
            }
        }
        draft.edit { placeCursorBeforeCharAt(3) }
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodesWithText("/greet").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("src/hello.kt").fetchSemanticsNodes().size)
        draft.edit { placeCursorBeforeCharAt(length) }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("/greet").fetchSemanticsNodes().size)
        assertEquals(1, compose.onAllNodesWithText("src/hello.kt").fetchSemanticsNodes().size)
    }

    @Test
    fun anEmailAddressOpensNoList() {
        val queries = mutableListOf<String?>()
        mentionMenu("me@example.com", FileMatches("example.com", listOf("src/hello.kt"), searching = false), queries)
        compose.waitForIdle()
        assertEquals(listOf<String?>(null), queries)
        assertEquals(0, compose.onAllNodesWithText("src/hello.kt").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Searching files").fetchSemanticsNodes().size)
    }
    private fun contextSheet(usage: ContextUsage) = compose.setContent { FactoryTheme { Column { ContextSheet(usage) } } }

    @Test
    fun theContextSheetShowsTheBreakdownInDesktopsWords() {
        contextSheet(
            ContextUsage.Loaded(
                ContextBreakdown("m1", NonBlankString("Model One"), contextBudget = 200_000, usedTokens = 12_345, freeTokens = 187_655, categories = listOf(ContextCategory("System prompt", 12_345, "system"))),
            ),
        )
        listOf("Context Usage", "Model One", "12.3K/200K tokens (6.2%) · compaction at 200K", "System prompt", "12.3K tokens (6.2%)", "Free Space", "187.7K tokens (93.8%)")
            .forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("Token counts reflect raw LLM tokens and not Factory Standard Credits.").assertExists()
    }

    @Test
    fun theContextSheetSaysWhenItLoadsOrFails() {
        var usage by mutableStateOf<ContextUsage>(ContextUsage.Loading)
        compose.setContent { FactoryTheme { Column { ContextSheet(usage) } } }
        compose.onNodeWithText("Loading context breakdown...").assertIsDisplayed()
        usage = ContextUsage.Failed
        compose.onNodeWithText("Failed to load context breakdown.").assertIsDisplayed()
    }

    private fun shot(id: String) = Attachment.Image(id, byteArrayOf(), 2048, 1536, byteArrayOf())

    @Test
    fun removingTheSecondImageLeavesTheFirstAndTheThird() {
        var draft by mutableStateOf(AttachmentDraft(listOf(shot("a"), shot("b"), shot("c"))))
        compose.setContent {
            FactoryTheme {
                AttachmentStrip(draft, noImagesModel = null) { id -> draft = draft.copy(items = draft.items.filterNot { it.id == id }) }
            }
        }
        listOf("Attached image 1", "Attached image 2", "Attached image 3").forEach { compose.onNodeWithContentDescription(it).assertExists() }
        compose.onNodeWithContentDescription("Remove image 2").performClick()
        compose.waitForIdle()
        assertEquals(listOf("a", "c"), draft.items.map { it.id })
        assertEquals(0, compose.onAllNodesWithContentDescription("Attached image 3").fetchSemanticsNodes().size)
        compose.onNodeWithContentDescription("Remove image 2").assertExists()
    }

    @Test
    fun aFileShowsAsANamedChipThatRemoves() {
        var removed: String? = null
        val draft = AttachmentDraft(listOf(Attachment.Document("d", "notes.txt", DocumentKind.Text, byteArrayOf())), Skipped("big.pdf", SkipReason.TooLarge))
        compose.setContent { FactoryTheme { AttachmentStrip(draft, noImagesModel = null) { removed = it } } }
        compose.onNodeWithText("1 attached").assertIsDisplayed()
        compose.onNodeWithText("notes.txt").assertIsDisplayed()
        compose.onNodeWithText("Skipped big.pdf, over 5 MB").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove file notes.txt").performClick()
        assertEquals("d", removed)
    }

    @Test
    fun aStripWithOnlyASkipNoticeHasNoCount() {
        compose.setContent { FactoryTheme { AttachmentStrip(AttachmentDraft(skipped = Skipped("a.zip", SkipReason.Unsupported)), noImagesModel = null) {} } }
        compose.onNodeWithText("Skipped a.zip, unsupported format").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("attached", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun thumbnailsAndFileChipsShareOneHeightAndTop() {
        val draft = AttachmentDraft(listOf(shot("a"), Attachment.Document("d", "notes.txt", DocumentKind.Text, byteArrayOf())))
        compose.setContent { FactoryTheme { AttachmentStrip(draft, noImagesModel = null) {} } }
        val image = compose.onNodeWithContentDescription("Attached image 1").getBoundsInRoot()
        val chip = compose.onNodeWithText("notes.txt").getBoundsInRoot()
        assertEquals(56.dp, image.bottom - image.top)
        assertEquals(image.bottom - image.top, chip.bottom - chip.top)
        assertEquals(image.top, chip.top)
    }

    @Test
    fun theStripCountsItsAttachmentsAndFadesAtTheEdgeThatScrolls() {
        val draft = AttachmentDraft(List(10) { shot("s$it") })
        var surface = Color.Unspecified
        var tile = Color.Unspecified
        compose.setContent {
            FactoryTheme {
                surface = FactoryTheme.colors.surface
                tile = FactoryTheme.colors.borderInner
                Box(Modifier.width(360.dp).background(FactoryTheme.colors.surface)) { AttachmentStrip(draft, noImagesModel = null) {} }
            }
        }
        compose.onNodeWithText("10 attached").assertIsDisplayed()
        val strip = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
        fun edges(): Pair<Color, Color> {
            val bitmap = strip.captureToImage().asAndroidBitmap()
            val y = bitmap.height / 2
            return Color(bitmap.getPixel(1, y)) to Color(bitmap.getPixel(bitmap.width - 2, y))
        }
        val (start, end) = edges()
        assertClose(tile, start)
        assertClose(surface, end)
        compose.onNodeWithContentDescription("Attached image 10").performScrollTo()
        compose.waitForIdle()
        val (startAfter, endAfter) = edges()
        assertClose(surface, startAfter)
        assertClose(tile, endAfter)
    }

    @Test
    fun aStripThatFitsDoesNotFade() {
        var tile = Color.Unspecified
        compose.setContent {
            FactoryTheme {
                tile = FactoryTheme.colors.borderInner
                Box(Modifier.width(360.dp).background(FactoryTheme.colors.surface)) { AttachmentStrip(AttachmentDraft(listOf(shot("a"))), noImagesModel = null) {} }
            }
        }
        val bitmap = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)).captureToImage().asAndroidBitmap()
        assertClose(tile, Color(bitmap.getPixel(1, bitmap.height / 2)))
    }

    @Test
    fun anEmptySkipListShowsNoNotice() {
        compose.setContent { FactoryTheme { AttachmentStrip(AttachmentDraft(skipped = Skipped(emptyList())), noImagesModel = null) {} } }
        assertEquals(0, compose.onAllNodesWithText("Skipped", substring = true).fetchSemanticsNodes().size)
    }

    private fun assertClose(expected: Color, actual: Color) {
        val close = listOf(expected.red - actual.red, expected.green - actual.green, expected.blue - actual.blue).all { kotlin.math.abs(it) < 0.06f }
        assertTrue("expected $expected but was $actual", close)
    }

    @Test
    fun sendDimsWithTheReasonOnAModelWithoutImageSupport() {
        val draft = AttachmentDraft(listOf(shot("a")))
        var sent = 0
        compose.setContent {
            FactoryTheme {
                Composer(
                    draft = rememberTextFieldState("What is this?"),
                    prompt = ComposerPrompt.Message,
                    status = StatusMode.Idle,
                    queued = 0,
                    working = false,
                    block = sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, noImages = true),
                    onSend = { sent++ },
                    onStop = {},
                    controls = {},
                    rotatePhrases = false,
                    noImagesModel = "GLM-5.3",
                    attachments = { AttachmentStrip(draft, noImagesModel = "GLM-5.3") {} },
                )
            }
        }
        val reason = "GLM-5.3 can't read images. Remove them or pick another model."
        compose.onNodeWithText(reason).assertIsDisplayed()
        compose.onNode(hasContentDescription("Send") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, reason)).assertIsNotEnabled()
        assertEquals(0, sent)
    }

    @Test
    fun attachmentsAloneCanBeSent() {
        assertEquals(null, sendBlock(ready = true, hasText = false, pendingPermission = false, pendingQuestion = false, hasAttachments = true))
        assertEquals(SendBlock.Empty, sendBlock(ready = true, hasText = false, pendingPermission = false, pendingQuestion = false))
        assertEquals(SendBlock.NoImageSupport, sendBlock(ready = true, hasText = false, pendingPermission = false, pendingQuestion = false, hasAttachments = true, noImages = true))
    }

    @Test
    fun aSentMessageShowsItsPhotoAndItsFiles() {
        compose.setContent {
            FactoryTheme {
                TranscriptRow(TranscriptItem.UserMessage("u1", "Look", images = listOf(MessageImage("", "image/jpeg")), files = listOf(MessageFile("notes.txt", "text/plain"), MessageFile(null, "application/pdf"))))
            }
        }
        compose.onNodeWithContentDescription("Attached image 1").assertExists()
        compose.onNodeWithText("notes.txt").assertIsDisplayed()
        compose.onNodeWithText("Untitled Document").assertIsDisplayed()
        compose.onNodeWithText("Look").assertIsDisplayed()
    }

    @Test
    fun theAttachButtonOffersPhotosAndFiles() {
        compose.setContent { FactoryTheme { Row { AttachButton(onPicked = {}) } } }
        compose.onNodeWithContentDescription("Attach file").performClick()
        compose.onNodeWithText("Photos").assertIsDisplayed()
        compose.onNodeWithText("Files").assertIsDisplayed()
    }

    @Test
    fun attachmentsAloneCanBeQueuedDuringATurn() {
        compose.setContent {
            FactoryTheme {
                Composer(
                    draft = rememberTextFieldState(""),
                    prompt = ComposerPrompt.Message,
                    status = StatusMode.Idle,
                    queued = 0,
                    working = true,
                    block = sendBlock(ready = true, hasText = false, pendingPermission = false, pendingQuestion = false, hasAttachments = true),
                    onSend = {},
                    onStop = {},
                    controls = {},
                    rotatePhrases = false,
                    hasAttachments = true,
                )
            }
        }
        compose.onNodeWithContentDescription("Send").assertExists()
    }

    @Test
    fun sendWaitsWhileAPickIsStillBeingRead() {
        assertEquals(SendBlock.Attaching, sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, attaching = true))
        assertEquals(SendBlock.Attaching, sendBlock(ready = true, hasText = false, pendingPermission = false, pendingQuestion = false, attaching = true))
    }

    @Test
    fun queuedPhotosLeaveTheTranscriptItsRoom() {
        val photos = List(MAX_ATTACHMENTS) { MessageImage("", "image/jpeg") }
        compose.setContent {
            FactoryTheme {
                Box(Modifier.width(320.dp).testTag("queued")) {
                    QueuedStrip(List(3) { QueuedMessage("q$it", "Photos $it", photos) })
                }
            }
        }
        val bounds = compose.onNodeWithTag("queued").getBoundsInRoot()
        val height = bounds.bottom - bounds.top
        assertTrue("the queue is $height tall", height <= QUEUED_STRIP_MAX_HEIGHT)
    }

    @Test
    fun aMessageTooLongForOneFrameCannotBeSent() {
        assertEquals(SendBlock.TooLong, sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, hasAttachments = true, tooLong = true))
    }

    @Test
    fun aPickBeingReadOutranksALongDraftWhichOutranksNoImages() {
        assertEquals(SendBlock.Attaching, sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, hasAttachments = true, attaching = true, tooLong = true, noImages = true))
        assertEquals(SendBlock.TooLong, sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, hasAttachments = true, tooLong = true, noImages = true))
        assertEquals(SendBlock.Attaching, sendBlock(ready = true, hasText = true, pendingPermission = false, pendingQuestion = false, hasAttachments = true, attaching = true, noImages = true))
    }

    private fun registerFakeVoiceRecognizer() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val info = ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "com.example.voice"; name = "Recognizer"; applicationInfo = app.applicationInfo } }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, info)
    }

    private fun assertNewSessionChipsReadableAt360dp(
        fontScale: Float,
        mode: String = MODE_NORMAL,
        modeLabel: String = "Normal Mode",
    ) {
        registerFakeVoiceRecognizer()

        val model = ModelInfo("gpt-6-luna", NonBlankString("GPT-6 Luna"), NonBlankString("GPT-6 Luna"), "openai", listOf("low", "medium", "high"), "high")
        val machine = MachineUi(Machine(MachineId("box"), "Workstation", Kind.BYOM, "", "", listOf("/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val defaults = SessionDefaults(
            SessionSettings(model.id, "high", interactionMode = mode, autonomyLevel = "high"),
            listOf(model),
        )
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                FactoryTheme {
                    NewSessionScreen(
                        machines = listOf(machine),
                        folders = { it.machine.repoDirs },
                        defaults = { defaults },
                        onLoadDefaults = {},
                        turn = null,
                        onStart = { _, _, _, _, _ -> true },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText(modeLabel).assertIsDisplayed()
        val modelNode = compose.onNode(hasContentDescription("Model: GPT-6 Luna"))
        val controls = listOf(
            "Model" to modelNode.getBoundsInRoot(),
            "Reasoning" to compose.onNode(hasContentDescription("Reasoning Level: High")).getBoundsInRoot(),
            "Autonomy" to compose.onNodeWithText("Autonomy").getBoundsInRoot(),
            "Autonomy bars" to compose.onNode(hasContentDescription("Autonomy: High (Allow all commands)")).getBoundsInRoot(),
            "Mode" to compose.onNode(hasContentDescription(modeLabel)).getBoundsInRoot(),
            "Voice" to compose.onNode(hasContentDescription("Start voice dictation")).getBoundsInRoot(),
            "Send" to compose.onNode(hasContentDescription("Send")).getBoundsInRoot(),
        )
        val report = controls.joinToString { (name, box) -> "$name ${box.left}..${box.right} y ${box.top}..${box.bottom}" }
        for ((name, box) in controls) {
            assertTrue("$name has unusable width at fontScale $fontScale: $report", box.width >= 20.dp)
            assertTrue("$name has unusable height at fontScale $fontScale: $report", box.height >= 39.5.dp)
            assertTrue("$name is outside 360dp at fontScale $fontScale: $report", box.left >= 0.dp && box.right <= 360.dp)
        }
        for (i in controls.indices) {
            for (j in i + 1 until controls.size) {
                val (aName, a) = controls[i]
                val (bName, b) = controls[j]
                val sameRow = a.top < b.bottom - 1.dp && b.top < a.bottom - 1.dp
                if (sameRow) {
                    assertTrue(
                        "$aName and $bName overlap at fontScale $fontScale: $report",
                        a.right <= b.left + 0.5.dp || b.right <= a.left + 0.5.dp,
                    )
                }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        modelNode.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertTrue("model chip laid out no text at fontScale $fontScale: $report", layouts.isNotEmpty())
        val layout = layouts.single()
        val visibleEnd = layout.getLineEnd(0, visibleEnd = true)
        assertTrue(
            "model name was hidden or truncated at fontScale $fontScale (visibleEnd=$visibleEnd, ellipsized=${layout.isLineEllipsized(0)}): $report",
            !layout.isLineEllipsized(0) && visibleEnd == "GPT-6 Luna".length,
        )
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun newSessionKeepsEveryChipAndTheModelNameVisibleAt360dpDefaultFont() = assertNewSessionChipsReadableAt360dp(1f)

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun newSessionKeepsEveryChipAndTheModelNameVisibleAt360dpFontScale13() = assertNewSessionChipsReadableAt360dp(1.3f)

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun newSessionKeepsEveryChipAndTheModelNameVisibleAt360dpFontScale20() = assertNewSessionChipsReadableAt360dp(2f)

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun newSessionKeepsSpecChipVisibleAt360dpFontScale20() = assertNewSessionChipsReadableAt360dp(2f, MODE_SPEC, "Spec Mode")

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun newSessionKeepsMissionChipVisibleAt360dpFontScale20() = assertNewSessionChipsReadableAt360dp(2f, MODE_MISSION, "Mission Mode")

    private fun assertNewSessionEditorAnchoredWhenDefaultsLoad(fontScale: Float) {
        registerFakeVoiceRecognizer()

        val model = ModelInfo("gpt-6-luna", NonBlankString("GPT-6 Luna"), NonBlankString("GPT-6 Luna"), "openai", listOf("low", "medium", "high"), "high")
        val machine = MachineUi(Machine(MachineId("box"), "Workstation", Kind.BYOM, "", "", listOf("/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val loadedDefaults = SessionDefaults(
            SessionSettings(model.id, "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
            listOf(model),
        )
        var currentDefaults by mutableStateOf<SessionDefaults?>(null)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                FactoryTheme {
                    NewSessionScreen(
                        machines = listOf(machine),
                        folders = { it.machine.repoDirs },
                        defaults = { currentDefaults },
                        onLoadDefaults = {},
                        turn = null,
                        onStart = { _, _, _, _, _ -> true },
                    )
                }
            }
        }
        compose.waitForIdle()
        assertTrue(
            "expected loading placeholder before defaults load",
            compose.onAllNodesWithContentDescription("Loading session settings").fetchSemanticsNodes().isNotEmpty(),
        )
        val beforeTop = compose.onNode(hasSetTextAction()).getBoundsInRoot().top

        currentDefaults = loadedDefaults
        compose.waitForIdle()
        val modelBox = compose.onNode(hasContentDescription("Model: GPT-6 Luna")).getBoundsInRoot()
        val modeBox = compose.onNode(hasContentDescription("Normal Mode")).getBoundsInRoot()
        assertTrue(
            "expected controls to wrap at 360dp fontScale $fontScale (model=$modelBox, mode=$modeBox)",
            modeBox.top > modelBox.top + 1.dp,
        )
        val afterTop = compose.onNode(hasSetTextAction()).getBoundsInRoot().top
        assertEquals(
            "editor jumped when defaults loaded at fontScale $fontScale (before=$beforeTop, after=$afterTop)",
            beforeTop.value,
            afterTop.value,
            0.5f,
        )
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun newSessionKeepsEditorAnchoredWhenDefaultsWrapAt360dpDefaultFont() = assertNewSessionEditorAnchoredWhenDefaultsLoad(1f)

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun newSessionKeepsEditorAnchoredWhenDefaultsWrapAt360dpFontScale20() = assertNewSessionEditorAnchoredWhenDefaultsLoad(2f)
}

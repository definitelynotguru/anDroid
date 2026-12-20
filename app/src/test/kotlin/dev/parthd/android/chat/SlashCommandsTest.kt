package dev.parthd.android.chat

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.parthd.protocol.CustomCommand
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SkillInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SlashCommandsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun theTokenIsTheDraftsFirstWordWhileTheCursorIsInIt() {
        assertEquals(ComposerToken.Slash("", 0..0), composerToken("/", 1))
        assertEquals(ComposerToken.Slash("gr", 0..2), composerToken("/gr", 3))
        assertEquals(ComposerToken.Slash("greet", 0..5), composerToken("/greet Bob", 3))
        assertNull(composerToken("/greet Bob", 10))
        assertNull(composerToken("/greet Bob", 0))
        assertNull(composerToken("see /greet", 10))
        assertNull(composerToken(" /greet", 7))
        assertNull(composerToken("", 0))
    }

    @Test
    fun aPickReplacesTheTokenAndLeavesTheCursorAfterOneSpace() {
        assertEquals("/greet " to 7, replaceToken("/gr", ComposerToken.Slash("gr", 0..2), "/greet"))
        assertEquals("/greet Bob" to 7, replaceToken("/gr Bob", ComposerToken.Slash("gr", 0..2), "/greet"))
        assertEquals("/greet " to 7, replaceToken("/", ComposerToken.Slash("", 0..0), "/greet"))
    }

    @Test
    fun theBuiltInsAreDesktopsWithItsDescriptions() {
        assertEquals(listOf("compress", "compact", "context", "rename", "fork"), BUILT_IN_COMMANDS.map { it.name })
        val descriptions = BUILT_IN_COMMANDS.associate { command ->
            val source = command.source as CommandSource.BuiltIn
            command.name to (source.action to context.getString(source.description))
        }
        assertEquals(
            mapOf(
                "compress" to (BuiltInAction.Compress to "Compress the current session in place. Add instructions to customize the summary (alias: compact)"),
                "compact" to (BuiltInAction.Compress to "Alias for /compress"),
                "context" to (BuiltInAction.Context to "Show context window usage breakdown"),
                "rename" to (BuiltInAction.Rename to "Rename the current session (e.g. /rename My Title)"),
                "fork" to (BuiltInAction.Fork to "Fork this session into a new independent session"),
            ),
            descriptions,
        )
    }

    @Test
    fun aCustomCommandsHintFollowsItsDescription() {
        assertEquals("Say hi • <name>", commandDescription(CustomCommand("greet", "Say hi", NonBlankString("<name>"))))
        assertEquals("Say hi", commandDescription(CustomCommand("greet", "Say hi")))
        assertEquals("Say hi", commandDescription(FrameCodec.json.decodeFromString(CustomCommand.serializer(), """{"name":"greet","description":"Say hi","argumentHint":" "}""")))
    }

    @Test
    fun theListLeavesOutSkillsAUserCannotRunAndNamesThatAreTaken() {
        val list = slashCommands(
            custom = listOf(CustomCommand("greet", "Say hi", NonBlankString("<name>")), CustomCommand("Compress", "Shadowed"), CustomCommand("verify", "Check")),
            skills = listOf(
                SkillInfo("review", NonBlankString("Reviews a diff")),
                SkillInfo("off", enabled = false),
                SkillInfo("auto", userInvocable = false),
                SkillInfo("GREET", NonBlankString("Shadowed")),
                SkillInfo("probe-skill", enabled = true, userInvocable = true),
            ),
        )
        assertEquals(
            listOf(
                "compress" to "BuiltIn", "compact" to "BuiltIn", "context" to "BuiltIn", "rename" to "BuiltIn", "fork" to "BuiltIn",
                "greet" to "Custom", "verify" to "Custom",
                "review" to "Skill", "probe-skill" to "Skill",
            ),
            list.map { it.name to it.source.javaClass.simpleName },
        )
        assertEquals("Say hi • <name>", list.first { it.name == "greet" }.description)
        assertEquals("Reviews a diff", list.first { it.name == "review" }.description)
    }

    @Test
    fun matchesKeepTheGroupsAndPutPrefixesFirst() {
        val list = slashCommands(
            custom = listOf(CustomCommand("prereview", "Pre"), CustomCommand("review-pr", "Review")),
            skills = listOf(SkillInfo("frontend-review"), SkillInfo("release")),
        )
        assertEquals(
            listOf("rename", "compress", "review-pr", "prereview", "release", "frontend-review"),
            matchCommands(list, "re").map { it.name },
        )
        assertEquals(list, matchCommands(list, ""))
        assertEquals(listOf("context"), matchCommands(list, "CONT").map { it.name })
        assertEquals(emptyList<SlashCommand>(), matchCommands(list, "zzz"))
    }

    @Test
    fun aBuiltInRunsOnlyAsTheDraftsFirstWord() {
        assertEquals(BuiltInCall(BuiltInAction.Compress, "keep the API notes"), builtInCall("/compress keep the API notes"))
        assertEquals(BuiltInCall(BuiltInAction.Compress, ""), builtInCall("/compact  "))
        assertEquals(BuiltInCall(BuiltInAction.Context, ""), builtInCall("/context"))
        assertEquals(BuiltInCall(BuiltInAction.Rename, "My Title"), builtInCall("/rename  My Title "))
        assertEquals(BuiltInCall(BuiltInAction.Fork, ""), builtInCall("/fork"))
        assertNull(builtInCall("/greet Bob"))
        assertNull(builtInCall("/forked"))
        assertNull(builtInCall("see /fork"))
        assertNull(builtInCall("fork"))
        // The menu opens only on a slash at the very start, so a send agrees with it.
        assertNull(builtInCall("  /fork"))
    }

    @Test
    fun tokenCountsReadAsDesktopsDo() {
        assertEquals("999", compactTokens(999))
        assertEquals("1K", compactTokens(1_000))
        assertEquals("1.5K", compactTokens(1_520))
        assertEquals("200K", compactTokens(200_000))
        assertEquals("2M", compactTokens(2_000_000))
        assertEquals("1.2B", compactTokens(1_240_000_000))
        assertEquals("999.9K", compactTokens(999_949))
        assertEquals("1M", compactTokens(999_950))
        assertEquals("999.9M", compactTokens(999_949_999))
        assertEquals("1B", compactTokens(999_950_000))
        assertEquals("0.0%", tokenPercent(10, 0))
        assertEquals("0.0%", tokenPercent(0, 200_000))
        assertEquals("<0.1%", tokenPercent(1, 200_000))
        assertEquals("6.2%", tokenPercent(12_345, 200_000))
        assertEquals("100.0%", tokenPercent(200_000, 200_000))
    }
}

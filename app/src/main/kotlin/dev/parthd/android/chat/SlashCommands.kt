package dev.parthd.android.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import dev.parthd.android.R
import dev.parthd.protocol.CustomCommand
import dev.parthd.protocol.SkillInfo

/** The built-ins the phone runs itself, through a daemon method or a sheet. */
enum class BuiltInAction { Compress, Context, Rename, Fork }

sealed interface CommandSource {
    data class BuiltIn(val action: BuiltInAction, @StringRes val description: Int) : CommandSource

    data object Custom : CommandSource

    data object Skill : CommandSource
}

/** One row of the command menu. A built-in's description is its source's string resource. */
data class SlashCommand(val name: String, val source: CommandSource, val description: String = "")

/** Desktop's built-ins that the phone offers, with its descriptions. */
internal val BUILT_IN_COMMANDS: List<SlashCommand> = emptyList()

/** Desktop's list: the built-ins, custom commands, then the skills a user can run, each name once. */
internal fun slashCommands(custom: List<CustomCommand>, skills: List<SkillInfo>): List<SlashCommand> = emptyList()

internal fun commandDescription(command: CustomCommand): String = ""

/** The commands whose name holds [query], grouped by source; within a group a name that starts with it comes first. */
internal fun matchCommands(commands: List<SlashCommand>, query: String): List<SlashCommand> = emptyList()

/** A built-in typed as the draft's first word, with the text after it. */
data class BuiltInCall(val action: BuiltInAction, val args: String)

internal fun builtInCall(text: String): BuiltInCall? = null

/** What a send did with the draft. */
enum class Submitted { Sent, NotSent, NeedsTitle, OpenContext }

/** \`/compress\` from its call until the daemon answers, then the count it reported. */
sealed interface Compaction {
    data object Idle : Compaction

    data object Running : Compaction

    data class Done(val removedCount: Int) : Compaction
}

/** A line the menu shows in its place after a send. */
sealed interface SlashNotice {
    data object NeedsTitle : SlashNotice

    data class Compressed(val removedCount: Int) : SlashNotice
}

/** The command menu while the cursor is in a leading \`/\` token, else [notice] when set. */
@Composable
internal fun SlashMenu(draft: TextFieldState, commands: List<CustomCommand>?, skills: List<SkillInfo>?, notice: SlashNotice? = null) {
}

@Suppress("unused")
private val keep = R.string.chat_send

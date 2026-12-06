package dev.parthd.android.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.ui.theme.FactoryTheme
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
internal val BUILT_IN_COMMANDS: List<SlashCommand> = listOf(
    SlashCommand("compress", CommandSource.BuiltIn(BuiltInAction.Compress, R.string.slash_compress)),
    SlashCommand("compact", CommandSource.BuiltIn(BuiltInAction.Compress, R.string.slash_compact)),
    SlashCommand("context", CommandSource.BuiltIn(BuiltInAction.Context, R.string.slash_context)),
    SlashCommand("rename", CommandSource.BuiltIn(BuiltInAction.Rename, R.string.slash_rename)),
    SlashCommand("fork", CommandSource.BuiltIn(BuiltInAction.Fork, R.string.slash_fork)),
)

/** Desktop's list: the built-ins, custom commands, then the skills a user can run, each name once. */
internal fun slashCommands(custom: List<CustomCommand>, skills: List<SkillInfo>): List<SlashCommand> {
    val taken = BUILT_IN_COMMANDS.mapTo(mutableSetOf()) { it.name.lowercase() }
    val commands = custom.filter { taken.add(it.name.lowercase()) }.map { SlashCommand(it.name, CommandSource.Custom, commandDescription(it)) }
    val runnable = skills
        .filter { it.enabled != false && it.userInvocable != false && taken.add(it.name.lowercase()) }
        .map { SlashCommand(it.name, CommandSource.Skill, it.description.orEmpty()) }
    return BUILT_IN_COMMANDS + commands + runnable
}

internal fun commandDescription(command: CustomCommand): String =
    command.argumentHint?.takeIf { it.isNotBlank() }?.let { "${command.description} • $it" } ?: command.description

private fun group(source: CommandSource) = when (source) {
    is CommandSource.BuiltIn -> 0
    CommandSource.Custom -> 1
    CommandSource.Skill -> 2
}

/** The commands whose name holds [query], grouped by source; within a group a name that starts with it comes first. */
internal fun matchCommands(commands: List<SlashCommand>, query: String): List<SlashCommand> = commands
    .filter { it.name.contains(query, ignoreCase = true) }
    .sortedWith(compareBy({ group(it.source) }, { !it.name.startsWith(query, ignoreCase = true) }))

/** A built-in typed as the draft's first word, with the text after it. */
data class BuiltInCall(val action: BuiltInAction, val args: String)

internal fun builtInCall(text: String): BuiltInCall? {
    val message = text.trimEnd()
    if (!message.startsWith('/')) return null
    val end = message.indexOfFirst { it.isWhitespace() }.let { if (it < 0) message.length else it }
    val name = message.substring(1, end)
    val source = BUILT_IN_COMMANDS.firstOrNull { it.name.equals(name, ignoreCase = true) }?.source as? CommandSource.BuiltIn ?: return null
    return BuiltInCall(source.action, message.substring(end).trim())
}

enum class Submitted { Sent, NotSent, NeedsTitle, OpenContext, SaveFailed }

/** `/compress` from its call until the daemon answers, then the count it reported. */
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

/** [notice] when set, else the command menu while the cursor is in a leading `/` token. */
@Composable
internal fun SlashMenu(
    draft: TextFieldState,
    commands: List<CustomCommand>?,
    skills: List<SkillInfo>?,
    notice: SlashNotice? = null,
    onEdit: () -> Unit = {},
) {
    if (notice != null) {
        MenuFrame {
            Line(
                when (notice) {
                    SlashNotice.NeedsTitle -> stringResource(R.string.slash_rename_hint)
                    is SlashNotice.Compressed -> pluralStringResource(R.plurals.slash_compressed, notice.removedCount, notice.removedCount)
                },
            )
        }
        return
    }
    val selection = draft.selection
    if (!selection.collapsed) return
    val token = composerToken(draft.text, selection.start) as? ComposerToken.Slash ?: return
    val all = remember(commands, skills) { slashCommands(commands.orEmpty(), skills.orEmpty()) }
    val matches = remember(all, token.query) { matchCommands(all, token.query) }
    val list = rememberLazyListState()
    // Rows are keyed, so without this a new query keeps the old first row's place.
    LaunchedEffect(token.query) { list.scrollToItem(0) }
    MenuFrame {
        if (commands == null) Line(stringResource(R.string.slash_loading))
        if (commands != null && matches.isEmpty()) Line(stringResource(R.string.slash_empty))
        // Lazy, since a machine can have dozens of skills and the menu reopens on every leading slash.
        LazyColumn(Modifier.heightIn(max = 280.dp), state = list) {
            matches.forEachIndexed { index, command ->
                if (index == 0 || group(matches[index - 1].source) != group(command.source)) {
                    item(key = "group/${group(command.source)}") { GroupHeader(command.source) }
                }
                item(key = "${group(command.source)}/${command.name}") {
                    CommandRow(command) {
                        val (text, cursor) = replaceToken(draft.text.toString(), token, "/${command.name}")
                        draft.edit {
                            replace(0, length, text)
                            placeCursorBeforeCharAt(cursor)
                        }
                        onEdit()
                    }
                }
            }
        }
    }
}

@Composable
internal fun MenuFrame(content: @Composable ColumnScope.() -> Unit) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.surface
    Column(
        Modifier.fillMaxWidth().clip(shape).background(colors.surface).border(1.dp, colors.borderInner, shape).padding(vertical = 4.dp),
        content = content,
    )
}

@Composable
private fun GroupHeader(source: CommandSource) = BasicText(
    stringResource(
        when (source) {
            is CommandSource.BuiltIn -> R.string.slash_group_builtin
            CommandSource.Custom -> R.string.slash_group_custom
            CommandSource.Skill -> R.string.skills
        },
    ),
    Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 2.dp),
    style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary),
)

@Composable
private fun CommandRow(command: SlashCommand, onPick: () -> Unit) {
    val colors = FactoryTheme.colors
    val source = command.source
    val description = when {
        source is CommandSource.BuiltIn -> stringResource(source.description)
        source == CommandSource.Skill && command.description.isBlank() -> stringResource(R.string.slash_skill)
        else -> command.description
    }
    Column(
        Modifier.menuRow(onPick),
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        BasicText("/${command.name}", style = FactoryTheme.type.mono.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (description.isNotBlank()) {
            BasicText(description, style = FactoryTheme.type.caption.copy(color = colors.textSecondary), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The row shape the `/` and `@` menus share, tall enough for a name over a one-line description. */
internal fun Modifier.menuRow(onPick: () -> Unit) = fillMaxWidth()
    .heightIn(min = 48.dp)
    .clickable(role = Role.Button, onClick = onPick)
    .padding(horizontal = 12.dp, vertical = 6.dp)

@Composable
internal fun Line(text: String) = BasicText(
    text,
    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
    style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textSecondary),
)

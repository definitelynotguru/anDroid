package dev.parthd.android.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.chat.markdown.Markdown
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ToolConfirmation

/** proceed_edit needs an edited spec, which this app cannot produce yet. */
private const val PROCEED_EDIT = "proceed_edit"

private const val CANCEL = "cancel"

internal fun answerableOptions(request: PermissionRequest): List<PermissionOption> =
    request.options.filter { it.value != PROCEED_EDIT }.ifEmpty { listOf(PermissionOption("Cancel", CANCEL)) }

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    val colors = FactoryTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceRaised, FactoryTheme.shapes.surface)
            .border(1.dp, colors.borderOuter, FactoryTheme.shapes.surface)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
fun PermissionCard(request: PermissionRequest, onAnswer: (PermissionAnswer) -> Unit) {
    val colors = FactoryTheme.colors
    Card {
        SectionLabel(stringResource(R.string.chat_permission_title))
        Column(
            modifier = Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            request.toolUses.forEach { ToolConfirmationRow(it) }
        }
        val options = answerableOptions(request)
        options.forEachIndexed { index, option ->
            FactoryButton(
                text = option.label,
                onClick = { onAnswer(PermissionAnswer(option.value)) },
                modifier = Modifier.fillMaxWidth(),
                style = when {
                    option.value == CANCEL -> ButtonStyle.Text
                    index == 0 -> ButtonStyle.Primary
                    else -> ButtonStyle.Secondary
                },
            )
        }
        if (options.size != request.options.size && request.options.isNotEmpty()) {
            BasicText(stringResource(R.string.chat_permission_edit_unsupported), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }
    }
}

@Composable
private fun ToolConfirmationRow(confirmation: ToolConfirmation) {
    val colors = FactoryTheme.colors
    val run = toolRun(confirmation.toolUse.id, confirmation.toolUse.name, confirmation.toolUse.input, ToolStatus.Pending)
    val details = confirmation.details
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(run.title, style = FactoryTheme.type.mono.copy(color = colors.textSecondary), maxLines = 1)
            riskLabel(details?.impactLevel)?.let { (label, color) ->
                BasicText(
                    label,
                    modifier = Modifier.border(1.dp, color, FactoryTheme.shapes.control).padding(horizontal = 4.dp),
                    style = FactoryTheme.type.caption.copy(color = color),
                )
            }
        }
        val body = details?.fullCommand ?: details?.command ?: details?.filePath ?: run.header
        if (body.isNotBlank()) {
            BasicText(
                body,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface, FactoryTheme.shapes.surface)
                    .padding(8.dp),
                style = FactoryTheme.type.mono.copy(color = colors.textPrimary),
                maxLines = 8,
                overflow = TextOverflow.Ellipsis,
            )
        }
        details?.plan?.let { Markdown(it, FactoryTheme.type.caption.copy(color = colors.textPrimary)) }
        (details?.riskLevelReason ?: details?.reason)?.let {
            BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }
    }
}

@Composable
private fun riskLabel(level: String?) = when (level?.lowercase()) {
    "low" -> stringResource(R.string.chat_risk_low) to FactoryTheme.colors.successText
    "medium" -> stringResource(R.string.chat_risk_medium) to FactoryTheme.colors.warningText
    "high" -> stringResource(R.string.chat_risk_high) to FactoryTheme.colors.errorText
    else -> null
}

/** Picked options in the question's order, then the typed answer. Empty when unanswered. */
internal fun answerText(question: AskUserQuestion, picked: Set<String>, typed: String): String =
    (question.options.filter { it in picked } + listOfNotNull(typed.trim().takeIf { it.isNotEmpty() })).joinToString(", ")

/** Question index to picked options, flattened for a Bundle. */
internal val PickedAnswersSaver: Saver<SnapshotStateMap<Int, Set<String>>, Any> = listSaver(
    save = { picked -> picked.flatMap { (index, options) -> listOf(index, ArrayList(options)) } },
    restore = { saved ->
        mutableStateMapOf<Int, Set<String>>().apply {
            saved.chunked(2).forEach { (index, options) -> put(index as Int, (options as List<*>).map { it as String }.toSet()) }
        }
    },
)

/** Question index to typed answer. Only the text is kept, not the selection. */
internal val TypedAnswersSaver: Saver<Map<Int, TextFieldState>, Any> = listSaver(
    save = { typed -> typed.flatMap { (index, state) -> listOf(index, state.text.toString()) } },
    restore = { saved -> saved.chunked(2).associate { (index, text) -> index as Int to TextFieldState(text as String) } },
)

@Composable
fun AskUserCard(request: AskUserRequest, onAnswer: (AskUserAnswer) -> Unit) {
    val picked = rememberSaveable(request.requestId, saver = PickedAnswersSaver) { mutableStateMapOf() }
    val typed = rememberSaveable(request.requestId, saver = TypedAnswersSaver) { request.questions.associate { it.index to TextFieldState() } }
    fun text(question: AskUserQuestion) = answerText(question, picked[question.index].orEmpty(), typed[question.index]?.text?.toString().orEmpty())
    Card {
        Column(
            modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            request.questions.forEach { question ->
                QuestionBlock(
                    question = question,
                    picked = picked[question.index].orEmpty(),
                    typed = typed.getValue(question.index),
                    onPick = { option ->
                        val now = picked[question.index].orEmpty()
                        picked[question.index] = when {
                            !question.multiSelect -> if (option in now) emptySet() else setOf(option)
                            option in now -> now - option
                            else -> now + option
                        }
                    },
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            FactoryButton(
                stringResource(R.string.cancel),
                onClick = { onAnswer(AskUserAnswer(emptyList(), cancelled = true)) },
                style = ButtonStyle.Text,
            )
            FactoryButton(
                stringResource(R.string.chat_submit),
                onClick = {
                    onAnswer(AskUserAnswer(request.questions.map { AskUserAnswer.Answer(it.index, it.question, text(it)) }))
                },
                enabled = request.questions.all { text(it).isNotEmpty() },
            )
        }
    }
}

@Composable
private fun QuestionBlock(question: AskUserQuestion, picked: Set<String>, typed: TextFieldState, onPick: (String) -> Unit) {
    val colors = FactoryTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (question.topic.isNotBlank()) SectionLabel(question.topic)
        Markdown(question.question, FactoryTheme.type.body.copy(color = colors.textPrimary))
        if (question.multiSelect) {
            BasicText(stringResource(R.string.chat_ask_select_all), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }
        question.options.forEachIndexed { index, option ->
            val selected = option in picked
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(role = if (question.multiSelect) Role.Checkbox else Role.RadioButton) { onPick(option) }
                    .background(if (selected) colors.selected else colors.surface, FactoryTheme.shapes.control)
                    .border(1.dp, if (selected) colors.accentFill else colors.borderInner, FactoryTheme.shapes.control)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(20.dp).border(1.dp, colors.borderStrong, FactoryTheme.shapes.control),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText("${index + 1}", style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
                }
                BasicText(option, Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
            }
        }
        FactoryTextField(typed, placeholder = stringResource(R.string.chat_ask_free_text))
    }
}

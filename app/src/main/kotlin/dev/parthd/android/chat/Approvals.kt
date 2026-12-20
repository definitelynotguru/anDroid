package dev.parthd.android.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.chat.markdown.Markdown
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** proceed_edit needs an edited spec, which this app cannot produce yet. */
private const val PROCEED_EDIT = "proceed_edit"

private const val CANCEL = "cancel"

private const val EXIT_SPEC_MODE = "exit_spec_mode"

private const val PROPOSE_MISSION = "propose_mission"
private const val START_MISSION_RUN = "start_mission_run"
private const val RECOMMEND_MISSION = "recommend_mission"

private val RISK_LEVELS = setOf("low", "medium", "high")

/** Tools whose row shows a path rather than a command, as on desktop. */
private val FILE_TOOLS = setOf("Create", "Edit", "MultiEdit", "Read", "ApplyPatch")

/**
 * A missing label would leave its row empty, so it is named from its value instead, as in "Proceed always".
 */
internal fun answerableOptions(request: PermissionRequest): List<PermissionOption> =
    request.options
        .filter { it.value.value != PROCEED_EDIT }
        .ifEmpty { listOf(PermissionOption(NonBlankString("Cancel"), NonBlankString(CANCEL))) }
        .map { if (it.label == null) it.copy(label = NonBlankString(labelFromValue(it.value.value))) else it }

private fun labelFromValue(value: String): String =
    value.replace('_', ' ').trim().replaceFirstChar(Char::uppercaseChar).ifEmpty { value }

private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

/**
 * One row per tool use, with a Script's calls spread into a row each. Calls without a confirmation
 * type are dropped, and a Script whose calls are all dropped keeps its own row, so nothing is
 * approved blind. Blank or missing call names keep their confirmation with a fallback display name
 * so READ_FIRST gating and review rendering still see them.
 */
internal fun pendingTools(request: PermissionRequest): List<ToolConfirmation> = request.toolUses.flatMap { tool ->
    val calls = tool.details?.calls.orEmpty()
    if (tool.confirmationType != ToolConfirmation.SCRIPT || calls.isEmpty()) return@flatMap listOf(tool)
    calls.mapIndexedNotNull { index, call ->
        val confirmation = call.confirmation?.takeIf { it.type.isNotBlank() } ?: return@mapIndexedNotNull null
        val name = call.toolName?.value
            ?: confirmation.toolName?.value
            ?: tool.toolUse.name.takeIf { it.isNotBlank() }
            ?: "Tool"
        val input = call.toolInput as? JsonObject ?: JsonObject(emptyMap())
        ToolConfirmation(ToolUse("${tool.toolUse.id}:$index", name, input), confirmation.type, confirmation)
    }.ifEmpty { listOf(tool) }
}

/** `low`, `medium`, or `high`, from the confirmation first and the model's own guess second. */
internal fun riskLevel(tool: ToolConfirmation): String? =
    (tool.details?.impactLevel ?: tool.toolUse.input.text("riskLevel"))?.lowercase()?.takeIf { it in RISK_LEVELS }

internal fun riskReason(tool: ToolConfirmation): String? =
    tool.details?.riskLevelReason?.value ?: tool.toolUse.input.text("riskLevelReason")

internal fun toolTitle(tool: ToolConfirmation): String {
    val name = tool.toolUse.name
    if (tool.confirmationType == PROPOSE_MISSION) tool.details?.title?.value?.let { return it }
    if (name == "Execute") tool.toolUse.input.text("summary")?.let { return it }
    return toolDisplay(name).title
}

internal fun toolCommand(tool: ToolConfirmation): String? {
    val input = tool.toolUse.input
    val details = tool.details
    val name = tool.toolUse.name
    val command = when (name) {
        "Execute" -> input.text("command") ?: details?.fullCommand?.value ?: details?.command?.value
        in FILE_TOOLS -> input.text("file_path") ?: details?.filePath?.value
        else -> details?.fullCommand?.value ?: details?.command?.value ?: details?.filePath?.value ?: toolDisplay(name).header(input)
    }
    return command?.takeIf { it.isNotBlank() }
}

/** The markdown a spec or mission review shows in full. */
internal fun reviewMarkdown(tool: ToolConfirmation): String? = when (tool.confirmationType) {
    PROPOSE_MISSION -> tool.details?.proposal?.value
    else -> tool.details?.plan?.value
}

/**
 * Desktop's autonomy choices for carrying out an approved spec, in its order, with the value each
 * sends in this chat and in a new one.
 */
internal enum class SpecAutonomy(val value: String, val newChatValue: String, @param:StringRes val label: Int) {
    Off("proceed_once", "proceed_new_session", R.string.chat_spec_auto_off),
    Low("proceed_auto_run_low", "proceed_new_session_low", R.string.chat_spec_auto_low),
    Medium("proceed_auto_run_medium", "proceed_new_session_medium", R.string.chat_spec_auto_medium),
    High("proceed_auto_run_high", "proceed_new_session_high", R.string.chat_spec_auto_high),
    ;

    fun valueFor(target: SpecTarget): String = if (target == SpecTarget.NewChat) newChatValue else value
}

/** Desktop 0.202's "Continue in": this chat, or a new chat that starts with only the approved spec. */
internal enum class SpecTarget { ThisChat, NewChat }

/**
 * What the Approve Spec bar can offer: the levels the daemon accepts in each place, and how much
 * context a new chat saves. [newChat] is empty unless the screen can start a new chat and the
 * daemon says it lets the client do so (`supportsClientStartedHandoff`), as desktop requires.
 */
internal data class SpecOffer(val thisChat: List<SpecAutonomy>, val newChat: List<SpecAutonomy>, val contextSavingsPercent: Int?) {
    fun levels(target: SpecTarget): List<SpecAutonomy> = if (target == SpecTarget.NewChat) newChat else thisChat

    /** This chat, as on desktop, unless the daemon only offers a new one. */
    val defaultTarget: SpecTarget get() = if (thisChat.isEmpty()) SpecTarget.NewChat else SpecTarget.ThisChat
}

/**
 * The Approve Spec offer for a spec review, limited to the values the daemon offers, so a level
 * above the session's allowed autonomy is never sent. Null for any other request, or when the
 * daemon offers none of them, which leaves the numbered option list.
 */
internal fun specOffer(request: PermissionRequest, newChatAllowed: Boolean): SpecOffer? {
    val spec = pendingTools(request).firstOrNull { it.confirmationType == EXIT_SPEC_MODE } ?: return null
    val offered = request.options.mapTo(HashSet()) { it.value.value }
    val handoff = newChatAllowed && spec.details?.supportsClientStartedHandoff == true
    val thisChat = SpecAutonomy.entries.filter { it.value in offered }
    val newChat = if (handoff) SpecAutonomy.entries.filter { it.newChatValue in offered } else emptyList()
    if (thisChat.isEmpty() && newChat.isEmpty()) return null
    return SpecOffer(thisChat, newChat, spec.details?.contextSavingsPercent?.let { Math.round(it).toInt() })
}

/** Medium, as on desktop, unless the daemon left it out; then the first choice. */
internal fun defaultSpecChoice(choices: List<SpecAutonomy>): SpecAutonomy = choices.firstOrNull { it == SpecAutonomy.Medium } ?: choices.first()

/** What Confirm sends: a new chat asks the daemon to leave starting the session to this client. */
internal fun specAnswer(level: SpecAutonomy, target: SpecTarget): PermissionAnswer =
    PermissionAnswer(level.valueFor(target), clientStartsHandoffSession = if (target == SpecTarget.NewChat) true else null)

/** Why the agent suggests a mission, which desktop shows as plain text under the title. */
internal fun recommendReason(tool: ToolConfirmation): String? =
    if (tool.confirmationType != RECOMMEND_MISSION) null else tool.details?.reason?.value ?: tool.toolUse.input.text("reason")

/** How many other missions already run on the machine, for `start_mission_run`; null when none. */
internal fun otherRunningMissions(tool: ToolConfirmation): Int? =
    if (tool.confirmationType != START_MISSION_RUN) null else tool.details?.runningMissionCount?.takeIf { it > 0 }

internal fun isDroidShield(tool: ToolConfirmation) = tool.confirmationType == ToolConfirmation.DROID_SHIELD

/** Picked options in the question's order, then the typed answer. Empty when unanswered. */
internal fun answerText(question: AskUserQuestion, picked: Set<String>, typed: String): String =
    (question.options.filter { it in picked } + listOfNotNull(typed.trim().takeIf { it.isNotEmpty() })).joinToString(", ")

/** The position after [from], wrapping, of the first question not in [answered]; null when all are. */
internal fun nextUnanswered(questions: List<AskUserQuestion>, answered: Set<Int>, from: Int): Int? =
    (1..questions.size).map { (from + it) % questions.size }.firstOrNull { questions[it].index !in answered }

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

/** Question index to the answer committed for it. */
internal val CommittedAnswersSaver: Saver<SnapshotStateMap<Int, String>, Any> = listSaver(
    save = { answers -> answers.flatMap { (index, answer) -> listOf(index, answer) } },
    restore = { saved -> mutableStateMapOf<Int, String>().apply { saved.chunked(2).forEach { (index, answer) -> put(index as Int, answer as String) } } },
)

@Composable
private fun OfflineNote() {
    BasicText(
        stringResource(R.string.chat_offline_answer),
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.warningText),
    )
}

private fun Key.isActivationKey(): Boolean =
    this == Key.Enter || this == Key.NumPadEnter || this == Key.Spacebar || this == Key.DirectionCenter

private fun Modifier.blockCoveredActivation(covered: Boolean): Modifier = onPreviewKeyEvent { event ->
    covered && event.key.isActivationKey()
}

@Composable
private fun ApprovalButton(
    text: String,
    onClick: () -> Unit,
    style: ButtonStyle = ButtonStyle.Primary,
    enabled: Boolean = true,
) {
    val covered = LocalSurfaceFocus.current.covered
    FactoryButton(
        text = text,
        onClick = { if (!covered) onClick() },
        modifier = Modifier.focusProperties { canFocus = !covered },
        style = style,
        enabled = enabled,
    )
}

private val OptionRowShape = RoundedCornerShape(6.dp)

/** The rows a tap can pick, numbered from 1. The highlighted row has the selected fill. */
@Composable
private fun OptionRow(
    number: Int,
    highlighted: Boolean,
    enabled: Boolean,
    role: Role,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = FactoryTheme.colors
    val covered = LocalSurfaceFocus.current.covered
    val click = { if (!covered) onClick() }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .background(if (highlighted) colors.selected else Color.Transparent, OptionRowShape)
            .focusProperties { canFocus = !covered }
            .then(
                if (selected != null) {
                    Modifier.selectable(selected = selected, enabled = enabled, role = role, onClick = click)
                } else {
                    Modifier.clickable(enabled = enabled, role = role, onClick = click)
                },
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText("$number", Modifier.widthIn(min = 12.dp), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
        content()
    }
}

/**
 * Replaces the composer's input while a permission is pending: the tools waiting on it, then the
 * daemon's options as a numbered list. [position] and [total] count queued requests.
 */
@Composable
internal fun PermissionPrompt(
    request: PermissionRequest,
    position: Int,
    total: Int,
    online: Boolean,
    /** True where the screen opens the session a spec handoff makes, so "New chat" can be offered. */
    newChatAllowed: Boolean = false,
    onAnswer: (PermissionAnswer) -> Unit,
) {
    val colors = FactoryTheme.colors
    val covered = LocalSurfaceFocus.current.covered
    key(request.requestId) {
        var sent by remember { mutableStateOf(false) }
        // Checked here, not only through `enabled`, since a second key press can land before the rows recompose.
        val send: (PermissionAnswer) -> Unit = { answer ->
            if (!sent && !covered) {
                sent = true
                onAnswer(answer)
            }
        }
        val offer = specOffer(request, newChatAllowed)
        // Hoisted above the SPEC_PINNED_MIN_HEIGHT layout branch so resizing or folding across 220dp keeps selections intact.
        var approving by rememberSaveable(request.requestId) { mutableStateOf(false) }
        var target by rememberSaveable(request.requestId, offer) { mutableStateOf(offer?.defaultTarget ?: SpecTarget.ThisChat) }
        var wanted by rememberSaveable(request.requestId, offer) {
            mutableStateOf(offer?.let { defaultSpecChoice(it.levels(target)) } ?: SpecAutonomy.Medium)
        }
        BoxWithConstraints(Modifier.fillMaxWidth().blockCoveredActivation(covered)) {
            val bounded = constraints.hasBoundedHeight
            val pinSpecApproval = !bounded || maxHeight >= SPEC_PINNED_MIN_HEIGHT
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).background(colors.accentFill, CircleShape))
                    BasicText(
                        stringResource(R.string.chat_approval_waiting),
                        Modifier.weight(1f),
                        style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (total > 1) {
                        BasicText(
                            stringResource(R.string.chat_approval_position, position, total),
                            style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                            maxLines = 1,
                        )
                    }
                }
                SegmentDivider()
                if (offer != null && pinSpecApproval) {
                    PendingToolsPanel(request, if (bounded) Modifier.weight(1f, fill = false) else Modifier)
                    SegmentDivider()
                    if (!online) OfflineNote()
                    SpecApprovalBar(
                        offer = offer,
                        approving = approving,
                        onApprovingChange = { approving = it },
                        target = target,
                        onTargetChange = { target = it },
                        wanted = wanted,
                        onWantedChange = { wanted = it },
                        enabled = online && !sent,
                        bounded = bounded,
                        scrollableChoices = true,
                        onAnswer = send,
                    )
                } else {
                    // One bounded scroll holds both tool previews and choices so short screens never squeeze out details or clip options.
                    Column(
                        (if (bounded) Modifier.weight(1f, fill = false) else Modifier)
                            .fillMaxWidth()
                            .heightIn(max = PERMISSION_BODY_MAX_HEIGHT)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        PendingToolsContent(request)
                        SegmentDivider()
                        if (!online) OfflineNote()
                        if (offer != null) {
                            SpecApprovalBar(
                                offer = offer,
                                approving = approving,
                                onApprovingChange = { approving = it },
                                target = target,
                                onTargetChange = { target = it },
                                wanted = wanted,
                                onWantedChange = { wanted = it },
                                enabled = online && !sent,
                                bounded = false,
                                scrollableChoices = false,
                                onAnswer = send,
                            )
                        } else {
                            PermissionOptions(answerableOptions(request), enabled = online && !sent) { send(PermissionAnswer(it.value.value)) }
                            if (request.options.any { it.value.value == PROCEED_EDIT }) EditUnsupportedNote()
                        }
                    }
                }
            }
        }
    }
}

private val PERMISSION_BODY_MAX_HEIGHT = 520.dp
private val SPEC_PINNED_MIN_HEIGHT = 220.dp

/**
 * Desktop's spec review bar: Approve Spec and Keep iterating. Approve Spec opens "Proceed with
 * Spec", where an autonomy level for carrying out the plan is picked (Medium unless the daemon
 * does not offer it) and Confirm sends it. Where a new chat is offered, "Continue in" picks this
 * chat or a new one first, and the levels follow what the daemon offers there. Keep iterating
 * sends `cancel`, which keeps the session in spec mode.
 */
@Composable
private fun SpecApprovalBar(
    offer: SpecOffer,
    approving: Boolean,
    onApprovingChange: (Boolean) -> Unit,
    target: SpecTarget,
    onTargetChange: (SpecTarget) -> Unit,
    wanted: SpecAutonomy,
    onWantedChange: (SpecAutonomy) -> Unit,
    enabled: Boolean,
    bounded: Boolean,
    scrollableChoices: Boolean,
    onAnswer: (PermissionAnswer) -> Unit,
) {
    val colors = FactoryTheme.colors
    val levels = offer.levels(target)
    // A level missing from the new target falls back as desktop does, without forgetting the pick.
    val picked = if (wanted in levels) wanted else defaultSpecChoice(levels)
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        if (!approving) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                ApprovalButton(stringResource(R.string.chat_spec_approve), { onApprovingChange(true) }, enabled = enabled)
                ApprovalButton(stringResource(R.string.chat_spec_keep_iterating), { onAnswer(PermissionAnswer(CANCEL)) }, style = ButtonStyle.Secondary, enabled = enabled)
            }
        } else {
            BasicText(
                stringResource(if (target == SpecTarget.NewChat) R.string.chat_spec_proceed_new_chat else R.string.chat_spec_proceed),
                Modifier.padding(vertical = 8.dp),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
            )
            // The choices scroll, so the title and Confirm stay on screen above the plan panel on a short phone.
            Column(
                (if (bounded) Modifier.weight(1f, fill = false) else Modifier)
                    .fillMaxWidth()
                    .then(
                        if (scrollableChoices) {
                            Modifier.heightIn(max = SPEC_CHOICES_MAX_HEIGHT).verticalScroll(rememberScrollState())
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (offer.thisChat.isNotEmpty() && offer.newChat.isNotEmpty()) {
                    SpecLabel(stringResource(R.string.chat_spec_continue_in))
                    Column(Modifier.selectableGroup().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        SpecTarget.entries.forEachIndexed { index, place ->
                            val selected = place == target
                            OptionRow(index + 1, highlighted = selected, enabled = enabled, role = Role.RadioButton, onClick = { onTargetChange(place) }, selected = selected) {
                                Column(Modifier.weight(1f)) {
                                    val (title, description) = if (place == SpecTarget.NewChat) {
                                        R.string.chat_spec_new_chat to R.string.chat_spec_new_chat_description
                                    } else {
                                        R.string.chat_spec_this_chat to R.string.chat_spec_this_chat_description
                                    }
                                    BasicText(stringResource(title), style = FactoryTheme.type.ui.copy(color = if (enabled) colors.textPrimary else colors.textTertiary))
                                    val savings = offer.contextSavingsPercent?.takeIf { place == SpecTarget.NewChat }
                                        ?.let { " " + stringResource(R.string.chat_spec_context_savings, it) }.orEmpty()
                                    BasicText(stringResource(description) + savings, style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                                }
                            }
                        }
                    }
                }
                SpecLabel(stringResource(R.string.chat_spec_autonomy))
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    levels.forEachIndexed { index, choice ->
                        val selected = choice == picked
                        OptionRow(index + 1, highlighted = selected, enabled = enabled, role = Role.RadioButton, onClick = { onWantedChange(choice) }, selected = selected) {
                            BasicText(
                                stringResource(choice.label),
                                Modifier.weight(1f),
                                style = FactoryTheme.type.ui.copy(color = if (enabled) colors.textPrimary else colors.textTertiary),
                            )
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                ApprovalButton(stringResource(R.string.cancel), { onApprovingChange(false) }, style = ButtonStyle.Text, enabled = enabled)
                ApprovalButton(stringResource(R.string.chat_spec_confirm), { onAnswer(specAnswer(picked, target)) }, enabled = enabled)
            }
        }
    }
}

private val SPEC_CHOICES_MAX_HEIGHT = 280.dp

@Composable
private fun SpecLabel(text: String) {
    BasicText(text, Modifier.padding(bottom = 4.dp), style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textSecondary))
}

@Composable
private fun EditUnsupportedNote() {
    BasicText(
        stringResource(R.string.chat_permission_edit_unsupported),
        Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
        style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary),
    )
}

/** Touch picks a row; a hardware keyboard moves the highlight with Up and Down and picks with Enter. */
@Composable
private fun PermissionOptions(options: List<PermissionOption>, enabled: Boolean, onSelect: (PermissionOption) -> Unit) {
    val colors = FactoryTheme.colors
    val surfaceFocus = LocalSurfaceFocus.current
    val focusManager = LocalFocusManager.current
    val canRestore by rememberUpdatedState(surfaceFocus.canRestoreApprovalFocus)
    // Latched once per request key, so uncovering later never hands keyboard focus to an older prompt.
    val autoFocus = remember { surfaceFocus.canAutoFocusApprovals }
    var highlight by remember(options) { mutableIntStateOf(0) }
    var revealTick by remember(options) { mutableIntStateOf(0) }
    val requesters = remember(options) { List(options.size) { BringIntoViewRequester() } }
    var parentFocused by remember { mutableStateOf(false) }
    var subtreeFocused by remember { mutableStateOf(false) }
    var prevCovered by remember { mutableStateOf(surfaceFocus.covered) }
    var restoreOnUncover by remember { mutableStateOf(false) }
    if (surfaceFocus.covered != prevCovered) {
        if (surfaceFocus.covered) restoreOnUncover = subtreeFocused
        prevCovered = surfaceFocus.covered
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { if (autoFocus) focus.requestFocus() }
    LaunchedEffect(revealTick) {
        if (revealTick > 0) requesters.getOrNull(highlight)?.bringIntoView()
    }
    LaunchedEffect(surfaceFocus.covered) {
        if (surfaceFocus.covered) {
            if (subtreeFocused) focusManager.clearFocus()
        } else if (restoreOnUncover) {
            restoreOnUncover = false
            if (canRestore) focus.requestFocus()
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .focusRequester(focus)
            .focusProperties { canFocus = !surfaceFocus.covered }
            .onFocusChanged {
                subtreeFocused = it.hasFocus
                parentFocused = it.isFocused
            }
            .onPreviewKeyEvent { event ->
                if (surfaceFocus.covered || !parentFocused || event.type != KeyEventType.KeyDown || !enabled) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionUp -> {
                        highlight = (highlight - 1).coerceAtLeast(0)
                        revealTick++
                    }
                    Key.DirectionDown -> {
                        highlight = (highlight + 1).coerceAtMost(options.lastIndex)
                        revealTick++
                    }
                    Key.Enter, Key.NumPadEnter -> onSelect(options[highlight])
                    else -> return@onPreviewKeyEvent false
                }
                true
            }
            .focusable()
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEachIndexed { index, option ->
            val highlighted = index == highlight
            OptionRow(
                number = index + 1,
                highlighted = highlighted,
                enabled = enabled,
                role = Role.Button,
                onClick = { onSelect(option) },
                modifier = Modifier
                    .bringIntoViewRequester(requesters[index])
                    .onFocusChanged { if (it.isFocused) highlight = index },
            ) {
                BasicText(
                    option.label?.value ?: option.value.value,
                    Modifier.weight(1f),
                    style = FactoryTheme.type.ui.copy(
                        color = when {
                            !enabled -> colors.textTertiary
                            highlighted -> colors.textPrimary
                            else -> colors.textSecondary
                        },
                    ),
                )
            }
        }
    }
}

/** Desktop's pending-commands panel. Spec plans and mission proposals render in full, since a phone has no other place to read them. */
@Composable
private fun PendingToolsPanel(request: PermissionRequest, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
        PendingToolsContent(request)
    }
}

@Composable
private fun PendingToolsContent(request: PermissionRequest) {
    val colors = FactoryTheme.colors
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        pendingTools(request).forEach { tool ->
            PendingToolRow(tool)
            reviewMarkdown(tool)?.let { Markdown(it, FactoryTheme.type.caption.copy(color = colors.textPrimary)) }
        }
    }
}

@Composable
private fun riskText(level: String) = when (level) {
    "low" -> stringResource(R.string.chat_risk_low) to FactoryTheme.colors.textSecondary
    "medium" -> stringResource(R.string.chat_risk_medium) to FactoryTheme.colors.warningText
    else -> stringResource(R.string.chat_risk_high) to FactoryTheme.colors.errorText
}

/** Title, then risk and command on one wrapping line, capped at three lines until tapped. */
@Composable
private fun PendingToolRow(tool: ToolConfirmation) {
    val colors = FactoryTheme.colors
    val covered = LocalSurfaceFocus.current.covered
    val shield = isDroidShield(tool)
    val command = toolCommand(tool)
    val reason = riskReason(tool)
    val risk = riskLevel(tool)?.let { riskText(it) }
    var expanded by rememberSaveable(tool.toolUse.id) { mutableStateOf(false) }
    var shieldOpen by rememberSaveable(tool.toolUse.id) { mutableStateOf(false) }
    val expandable = command != null || reason != null
    Column(
        Modifier
            .fillMaxWidth()
            .focusProperties { canFocus = !covered }
            .clickable(enabled = expandable, onClickLabel = stringResource(if (expanded) R.string.chat_show_less else R.string.chat_show_more)) {
                if (!covered) expanded = !expanded
            },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(toolIcon(tool.toolUse.name)), null, Modifier.size(12.dp), colorFilter = ColorFilter.tint(colors.accentFill))
            BasicText(
                if (shield) stringResource(R.string.chat_droid_shield_title) else toolTitle(tool),
                Modifier.weight(1f),
                style = FactoryTheme.type.ui.copy(color = if (shield) colors.warningText else colors.textPrimary),
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val mono = FactoryTheme.type.mono
        val line = buildAnnotatedString {
            if (risk != null && !shield) {
                withStyle(SpanStyle(color = risk.second)) { append(risk.first) }
                if (command != null) withStyle(SpanStyle(color = colors.textTertiary)) { append(" • ") }
            }
            if (command != null) {
                // A zero-width space after each space lets lines break before tokens like ":app:test", which
                // Unicode line breaking otherwise glues to the word before.
                withStyle(SpanStyle(fontFamily = mono.fontFamily, fontSize = mono.fontSize, color = colors.textSecondary)) { append(command.replace(" ", " \u200B")) }
            }
        }
        if (line.isNotEmpty()) {
            BasicText(
                line,
                Modifier.padding(start = 18.dp),
                style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (expanded && reason != null) {
            BasicText(reason, Modifier.padding(start = 18.dp), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }
        recommendReason(tool)?.let { BasicText(it, Modifier.padding(start = 18.dp), style = FactoryTheme.type.caption.copy(color = colors.textSecondary)) }
        otherRunningMissions(tool)?.let { count ->
            BasicText(
                pluralStringResource(R.plurals.mission_other_running, count, count),
                Modifier.padding(start = 18.dp),
                style = FactoryTheme.type.caption.copy(color = colors.warningText),
            )
        }
        val shieldReason = tool.details?.reason?.value
        if (shield && shieldReason != null) {
            BasicText(
                stringResource(if (shieldOpen) R.string.chat_droid_shield_hide else R.string.chat_droid_shield_show),
                Modifier
                    .padding(start = 18.dp)
                    .focusProperties { canFocus = !covered }
                    .clickable(role = Role.Button) { if (!covered) shieldOpen = !shieldOpen }
                    .padding(vertical = 6.dp),
                style = FactoryTheme.type.caption.copy(color = colors.textSecondary, textDecoration = TextDecoration.Underline),
            )
            if (shieldOpen) {
                BasicText(shieldReason, Modifier.padding(start = 18.dp), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
            }
        }
    }
}

/**
 * Replaces the composer's input while an AskUser is pending: one question at a time behind topic
 * tabs. A single-select pick answers its question at once; the request goes out once every
 * question has an answer.
 */
@Composable
internal fun AskUserPrompt(request: AskUserRequest, online: Boolean, onCancel: () -> Unit, onAnswer: (AskUserAnswer) -> Unit) {
    key(request.requestId) { AskUserQuestions(request, online, onCancel, onAnswer) }
}

@Composable
private fun AskUserQuestions(request: AskUserRequest, online: Boolean, onCancel: () -> Unit, onAnswer: (AskUserAnswer) -> Unit) {
    val colors = FactoryTheme.colors
    val covered = LocalSurfaceFocus.current.covered
    val questions = request.questions
    var current by rememberSaveable { mutableIntStateOf(0) }
    val picked = rememberSaveable(saver = PickedAnswersSaver) { mutableStateMapOf() }
    val typed = rememberSaveable(saver = TypedAnswersSaver) { questions.associate { it.index to TextFieldState() } }
    val answers = rememberSaveable(saver = CommittedAnswersSaver) { mutableStateMapOf() }
    var sent by remember { mutableStateOf(false) }
    val enabled = online && !sent
    val question = questions.getOrNull(current)

    fun submit() {
        if (sent || covered) return
        sent = true
        onAnswer(AskUserAnswer(questions.map { AskUserAnswer.Answer(it.index, it.question, answers[it.index].orEmpty()) }))
    }

    fun commit(question: AskUserQuestion, answer: String) {
        if (sent || covered) return
        answers[question.index] = answer
        val next = nextUnanswered(questions, answers.keys, current)
        if (next == null) submit() else current = next
    }

    BoxWithConstraints(Modifier.fillMaxWidth().blockCoveredActivation(covered)) {
        val bounded = constraints.hasBoundedHeight
        Column(Modifier.fillMaxWidth()) {
        if (!online) OfflineNote()
        if (questions.size > 1) {
            TopicTabs(questions, current, enabled) { current = it }
            SegmentDivider()
        }
        val typedState = question?.let { typed.getValue(it.index) }
        val draft = question?.let { answerText(it, picked[it.index].orEmpty(), typedState?.text?.toString().orEmpty()) }.orEmpty()
        val typedText = typedState?.text?.toString()?.trim().orEmpty()
        val canCommit = question != null && (if (question.multiSelect) draft.isNotEmpty() else typedText.isNotEmpty())
        val commitCurrent = {
            if (question == null) {
                submit()
            } else if (canCommit) {
                commit(question, if (question.multiSelect) draft else typedText)
            }
        }
        if (question != null && typedState != null) {
            Column(
                (if (bounded) Modifier.weight(1f, fill = false) else Modifier)
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp).padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Markdown(question.question, FactoryTheme.type.body.copy(color = colors.textPrimary))
                    if (question.multiSelect) {
                        BasicText(stringResource(R.string.chat_ask_select_all), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
                    }
                }
                val chosen = picked[question.index].orEmpty()
                question.options.forEachIndexed { index, option ->
                    val checked = option in chosen
                    OptionRow(
                        index + 1,
                        highlighted = checked,
                        enabled = enabled,
                        role = if (question.multiSelect) Role.Checkbox else Role.RadioButton,
                        onClick = {
                            if (question.multiSelect) {
                                picked[question.index] = if (checked) chosen - option else chosen + option
                            } else {
                                picked[question.index] = setOf(option)
                                commit(question, option)
                            }
                        },
                    ) {
                        if (question.multiSelect) Checkbox(checked)
                        BasicText(
                            option,
                            Modifier.weight(1f),
                            style = FactoryTheme.type.ui.copy(color = if (enabled) colors.textPrimary else colors.textTertiary),
                        )
                    }
                }
                FreeTextRow(question.options.size + 1, typedState, enabled, onDone = commitCurrent)
            }
        }
        SegmentDivider()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ApprovalButton(stringResource(R.string.cancel), onClick = onCancel, style = ButtonStyle.Secondary, enabled = enabled)
            val othersOpen = questions.withIndex().any { (position, it) -> position != current && it.index !in answers }
            val readySubmit = enabled && (question == null || canCommit)
            ApprovalButton(
                stringResource(if (othersOpen) R.string.chat_ask_next else R.string.chat_submit),
                onClick = commitCurrent,
                style = if (readySubmit) ButtonStyle.Primary else ButtonStyle.Secondary,
                enabled = readySubmit,
            )
        }
        }
    }
}

/** Desktop's "Exit AskUser?" dialog. Stay, Back, and the scrim keep the question and its drafts. */
@Composable
internal fun AskUserExitSheet(visible: Boolean, onStay: () -> Unit, onAbort: () -> Unit) {
    val colors = FactoryTheme.colors
    BottomSheet(visible, onStay) {
        val covered = LocalSurfaceFocus.current.covered
        Column(Modifier.padding(16.dp).blockCoveredActivation(covered), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(stringResource(R.string.chat_ask_exit_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
            BasicText(stringResource(R.string.chat_ask_exit_body), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                ApprovalButton(stringResource(R.string.chat_ask_exit_stay), onStay, style = ButtonStyle.Secondary)
                ApprovalButton(stringResource(R.string.chat_ask_exit_abort), onAbort)
            }
        }
    }
}

@Composable
private fun TopicTabs(questions: List<AskUserQuestion>, current: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    val colors = FactoryTheme.colors
    val covered = LocalSurfaceFocus.current.covered
    val caption = FactoryTheme.type.caption
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        questions.forEachIndexed { position, question ->
            if (position > 0) BasicText("→", style = caption.copy(color = colors.textTertiary))
            BasicText(
                question.topic.ifBlank { stringResource(R.string.chat_ask_topic_fallback, question.index) },
                Modifier
                    .heightIn(min = 36.dp)
                    .focusProperties { canFocus = !covered }
                    .clickable(enabled = enabled, role = Role.Tab) { if (!covered) onSelect(position) }
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                style = caption.copy(color = if (position == current) colors.accentText else colors.textSecondary),
            )
        }
    }
}

@Composable
private fun Checkbox(checked: Boolean) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.control
    Box(
        Modifier
            .size(14.dp)
            .background(if (checked) colors.accentFill else Color.Transparent, shape)
            .border(1.5.dp, if (checked) colors.accentFill else colors.borderStrong, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) Image(painterResource(R.drawable.ic_check), null, Modifier.size(10.dp), colorFilter = ColorFilter.tint(colors.onAccent))
    }
}

/** The last numbered row, a free-text answer. Done commits it like the primary button. */
@Composable
private fun FreeTextRow(number: Int, state: TextFieldState, enabled: Boolean, onDone: () -> Unit) {
    val colors = FactoryTheme.colors
    val covered = LocalSurfaceFocus.current.covered
    val style = FactoryTheme.type.ui.copy(color = colors.textPrimary)
    val focus = remember { FocusRequester() }
    OptionRow(number, highlighted = state.text.isNotBlank(), enabled = enabled, role = Role.Button, onClick = { focus.requestFocus() }) {
        BasicTextField(
            state = state,
            modifier = Modifier.weight(1f).focusProperties { canFocus = !covered }.focusRequester(focus),
            enabled = enabled,
            textStyle = style,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = { if (!covered) onDone() },
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
            cursorBrush = SolidColor(colors.accentFill),
            decorator = { inner ->
                Box {
                    if (state.text.isEmpty()) BasicText(stringResource(R.string.chat_ask_free_text), style = style.copy(color = colors.textTertiary))
                    inner()
                }
            },
        )
    }
}

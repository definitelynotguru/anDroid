package dev.parthd.android.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.missions.ROLE_ORCHESTRATOR
import dev.parthd.android.missions.ROLE_WORKER
import dev.parthd.android.missions.missionRole
import dev.parthd.android.sessions.SessionKey
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.key
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.theme.FactoryTheme

internal const val REWIND_PREVIEW_TAG = "rewind preview"

/** What a user message's long press offers for a rewind. [blocked] says why it cannot start now. */
class RewindOffer(val blocked: String?, val start: (TranscriptItem.UserMessage) -> Unit)

/** Desktop hides rewind on mission orchestrators, their workers, and subagents' sessions, which the session's own load names. */
internal fun rewindable(state: SessionState): Boolean =
    state.mission == null &&
        state.callingSessionId == null &&
        state.decompSessionType != ROLE_ORCHESTRATOR &&
        state.decompSessionType != ROLE_WORKER &&
        missionRole(state.settings?.tags.orEmpty()) == null

/** Whether an open session may offer rewind. Not one [listed] as a mission's, or a [subagent]'s. */
internal fun rewindOffered(listed: SessionSummary?, subagent: Boolean = false): Boolean = !subagent && listed?.missionRole == null

/** Whether the session lists let an open session rewind: [Off] for a mission's or a subagent's, [Unknown] until they load. */
enum class RewindGate { Off, Unknown, On }

/** A session the lists leave out, such as an archived one or one found by search, is left to [rewindable]. */
internal fun rewindGate(sessions: SessionsState, key: SessionKey): RewindGate {
    val loaded = sessions as? SessionsState.Loaded ?: return RewindGate.Unknown
    if (key in loaded.subagents) return RewindGate.Off
    val listed = loaded.groups.firstNotNullOfOrNull { group -> group.sessions.firstOrNull { it.key == key } }
    return if (rewindOffered(listed)) RewindGate.On else RewindGate.Off
}

/** Desktop's "Rewind Conversation" confirm step, over the message it goes back to. While [blocked] says why, Rewind stays dim. */
@Composable
internal fun ColumnScope.RewindConfirm(message: String, rewind: Rewind, blocked: String?, onCancel: () -> Unit, onRewind: () -> Unit) {
    val colors = FactoryTheme.colors
    val running = rewind == Rewind.Running
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        BasicText(stringResource(R.string.chat_rewind_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
        BasicText(stringResource(R.string.chat_rewind_confirm), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
        BasicText(
            rewindPreview(message),
            Modifier
                .fillMaxWidth()
                .background(colors.surface, FactoryTheme.shapes.surface)
                .border(1.dp, colors.borderInner, FactoryTheme.shapes.surface)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag(REWIND_PREVIEW_TAG),
            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
        )
        if (rewind is Rewind.Failed) {
            BasicText(stringResource(R.string.chat_rewind_failed, rewind.message), style = FactoryTheme.type.caption.copy(color = colors.errorText))
        }
        // A turn that starts after the sheet opens would make the controller refuse the tap without a word.
        if (blocked != null && !running) BasicText(blocked, style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
        // Wraps rather than overflows, so both buttons stay on a narrow screen with large text.
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            FactoryButton(stringResource(R.string.cancel), onCancel, style = ButtonStyle.Text, enabled = !running)
            FactoryButton(stringResource(if (running) R.string.chat_rewind_running else R.string.chat_rewind_button), onRewind, enabled = !running && blocked == null)
        }
    }
}

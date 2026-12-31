package dev.parthd.android.inbox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.LocalSidebarToggle
import dev.parthd.android.MachineId
import dev.parthd.android.R
import dev.parthd.android.RequestKey
import dev.parthd.android.RequestKeySaver
import dev.parthd.android.SidebarToggle
import dev.parthd.android.chat.AskUserExitSheet
import dev.parthd.android.chat.AskUserPrompt
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.chat.PermissionPrompt
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.PermissionAnswer

/**
 * Desktop's Inbox: every pending permission and AskUser across the connected machines, oldest
 * first, each answerable in place with the same prompt the chat shows. [titleOf] names a request's
 * session from the session list; [online] says whether its machine can take an answer now.
 */
@Composable
fun InboxScreen(
    pending: List<PendingRequest>,
    titleOf: (PendingRequest) -> String?,
    machineNameOf: (MachineId) -> String?,
    online: (MachineId) -> Boolean,
    onOpen: (PendingRequest) -> Unit,
    onAnswerPermission: (PendingRequest, PermissionAnswer) -> Unit,
    onAnswerQuestion: (PendingRequest, AskUserAnswer) -> Unit,
) {
    val colors = FactoryTheme.colors
    val parentFocus = LocalSurfaceFocus.current
    val sidebarToggle = LocalSidebarToggle.current
    var exiting by rememberSaveable(stateSaver = RequestKeySaver) { mutableStateOf<RequestKey?>(null) }
    val question = exiting
        ?.let { key -> pending.firstOrNull { it.key == key } }
        ?.takeIf { online(it.machineId) }
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(covered = parentFocus.covered || question != null, autoFocusApprovals = false)) {
        Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(start = if (sidebarToggle == null) 16.dp else 0.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (sidebarToggle != null) SidebarToggle(sidebarToggle)
                BasicText(
                    text = stringResource(R.string.inbox_title),
                    modifier = Modifier.weight(1f),
                    style = FactoryTheme.type.title.copy(color = colors.textPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (pending.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BasicText(stringResource(R.string.inbox_empty_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary, textAlign = TextAlign.Center))
                    BasicText(stringResource(R.string.inbox_empty_body), style = FactoryTheme.type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center))
                }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
                items(pending, key = { "${it.machineId.value} ${it.requestId}" }) { request ->
                    InboxItem(
                        request = request,
                        title = titleOf(request),
                        machineName = machineNameOf(request.machineId),
                        online = online(request.machineId),
                        onOpen = { onOpen(request) },
                        onAnswerPermission = { onAnswerPermission(request, it) },
                        onAnswerQuestion = { onAnswerQuestion(request, it) },
                        onCancelQuestion = { exiting = request.key },
                    )
                }
            }
        }
        }
        LaunchedEffect(exiting, question) { if (exiting != null && question == null) exiting = null }
        AskUserExitSheet(
            visible = question != null,
            onStay = { exiting = null },
            onAbort = {
                exiting = null
                question?.let { onAnswerQuestion(it, AskUserAnswer(emptyList(), cancelled = true)) }
            },
        )
    }
}

@Composable
private fun InboxItem(
    request: PendingRequest,
    title: String?,
    machineName: String?,
    online: Boolean,
    onOpen: () -> Unit,
    onAnswerPermission: (PermissionAnswer) -> Unit,
    onAnswerQuestion: (AskUserAnswer) -> Unit,
    onCancelQuestion: () -> Unit,
) {
    val colors = FactoryTheme.colors
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BasicText(
                    title ?: stringResource(R.string.chat_title_pending),
                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                machineName?.let {
                    BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            FactoryButton(stringResource(R.string.inbox_open_session), onOpen, Modifier.offset(x = 12.dp), style = ButtonStyle.Text)
        }
        Column(Modifier.fillMaxWidth().border(1.dp, colors.borderInner, FactoryTheme.shapes.control)) {
            when (request) {
                is PendingRequest.Permission -> PermissionPrompt(request.request, 1, 1, online, onAnswer = onAnswerPermission)
                is PendingRequest.Question -> AskUserPrompt(request.request, online, onCancel = onCancelQuestion, onAnswer = onAnswerQuestion)
            }
        }
    }
}

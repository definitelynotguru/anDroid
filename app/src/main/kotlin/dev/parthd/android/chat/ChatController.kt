package dev.parthd.android.chat

import dev.parthd.android.auth.AuthState
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.auth.accountId
import dev.parthd.android.chat.changes.ChangesController
import dev.parthd.android.chat.changes.GitAction
import dev.parthd.android.chat.changes.gitActionMarker
import dev.parthd.android.chat.changes.gitActionPrompt
import dev.parthd.android.chat.changes.pullRequestLinks
import dev.parthd.android.chat.files.FilesController
import dev.parthd.android.chat.terminal.TerminalController
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.machines.folderExists
import dev.parthd.android.machines.isMissingFolder
import dev.parthd.android.machines.missingFolderMessage
import dev.parthd.android.sessions.SessionKey
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.CallTimeoutException
import dev.parthd.protocol.CompactSessionParams
import dev.parthd.protocol.ConnectionLostException
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.CustomCommand
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ExecuteRewindParams
import dev.parthd.protocol.FileSource
import dev.parthd.protocol.ForkSessionParams
import dev.parthd.protocol.GetSessionMessagesParams
import dev.parthd.protocol.ImageSource
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.ListFilesParams
import dev.parthd.protocol.ListModelsParams
import dev.parthd.protocol.LoadSessionParams
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NoParams
import dev.parthd.protocol.NotConnectedException
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.RenameSessionParams
import dev.parthd.protocol.SearchFilesParams
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionIdParams
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.SkillInfo
import dev.parthd.protocol.UpdateSessionDefaultsParams
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong

sealed interface ChatStatus {
    /** The machine has no Ready connection. The last transcript, if any, stays on screen. */
    data object Connecting : ChatStatus

    data object Loading : ChatStatus

    data object Ready : ChatStatus

    /** [gone] when the machine has no such session, so loading it again cannot work. */
    data class Failed(val message: String, val gone: Boolean = false) : ChatStatus
}

/**
 * One open session. It loads the session whenever its machine's connection becomes Ready, so a
 * reconnect reloads it, and feeds that connection's events for the session through [reduce].
 * It lives in the app, not the Activity, so a rotation keeps the transcript.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatController internal constructor(
    val machineId: String,
    val sessionId: String,
    private val connections: StateFlow<Map<String, DaemonConnection>>,
    private val credentials: CredentialSource,
    private val broker: ApprovalsBroker,
    parent: CoroutineScope,
    private val debug: DebugLog = DebugLog.None,
    private val messageLimit: Int = MESSAGE_LIMIT,
    private val legacy: LegacyOverrides = LegacyOverrides(parent, debug),
    private val attachContext: CoroutineContext = Dispatchers.Default,
    private val onTurnStarted: () -> Unit = {},
    private val specHandoffs: SpecHandoffs = SpecHandoffs(),
    private val onRenamed: (title: String) -> Unit = {},
    private val onArchived: (archivedAt: String) -> Unit = {},
    private val onForked: (sessionId: String, title: String, cwd: String?) -> Unit = { _, _, _ -> },
    /** All active first turns for the signed-in account, scoped to this session by [firstTurn] and [unknownFirstTurn]. */
    firstTurns: StateFlow<List<FirstTurn>> = MutableStateFlow(emptyList()),
    private val onRetryFirstTurn: (attempt: String, text: String, attachments: List<Attachment>) -> RetryStart = { _, _, _ -> RetryStart.NotReady },
    private val onDiscardFirstTurn: (attempt: String) -> Boolean = { true },
    private val onSendReplacement: ((text: String, attachments: List<Attachment>, skipped: Skipped?, retry: RetryAttempt?) -> Boolean)? = null,
    /** Per-session retry slot, shared with [ChatSessions] so retries and late lookups agree on one owner. */
    private val unanswered: UnansweredSlot = UnansweredSlot(),
    private val loadTimeout: Duration = LOAD_TIMEOUT,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))

    /** The first message that waits in this session after the daemon did not take it. */
    val firstTurn: StateFlow<FirstTurn?> = firstTurns
        .map { it.waitingIn(machineId, sessionId) }
        .stateIn(scope, SharingStarted.Eagerly, firstTurns.value.waitingIn(machineId, sessionId))

    /** An unverified first message for this session whose delivery is still being checked. */
    val unknownFirstTurn: StateFlow<FirstTurn?> = firstTurns
        .map { it.unknownIn(machineId, sessionId) }
        .stateIn(scope, SharingStarted.Eagerly, firstTurns.value.unknownIn(machineId, sessionId))
    private val session = MutableStateFlow(SessionState())
    private val retries = MutableStateFlow(0)

    // load_session replaces the transcript and never contains a message the daemon refused, so a reload puts these back where they sat. Confined to settingsLock.
    private var failedSends: List<TranscriptItem.Error> = emptyList()

    val state: StateFlow<SessionState> = combine(session, broker.pending) { current, pending ->
        val mine = pending.forSession(machineId, sessionId)
        current.copy(
            pendingPermissions = mine.filterIsInstance<PendingRequest.Permission>().map { it.request },
            pendingQuestions = mine.filterIsInstance<PendingRequest.Question>().map { it.request },
        )
    }.stateIn(scope, SharingStarted.Eagerly, SessionState())

    private val _status = MutableStateFlow<ChatStatus>(ChatStatus.Connecting)
    val status: StateFlow<ChatStatus> = _status.asStateFlow()

    private val _models = MutableStateFlow<List<ModelInfo>>(emptyList())

    /** From `daemon.list_models`, for the model chip. Disabled models are left out. */
    val models: StateFlow<List<ModelInfo>> = _models.asStateFlow()

    private val _skills = MutableStateFlow<List<SkillInfo>?>(null)

    /** From `daemon.list_skills`; null until it answers. */
    val skills: StateFlow<List<SkillInfo>?> = _skills.asStateFlow()

    private val _commands = MutableStateFlow<List<CustomCommand>?>(null)

    /** From `daemon.list_commands`, once per session; null until it answers, empty when it fails. */
    val commands: StateFlow<List<CustomCommand>?> = _commands.asStateFlow()

    private val _compaction = MutableStateFlow<Compaction>(Compaction.Idle)
    val compaction: StateFlow<Compaction> = _compaction.asStateFlow()

    private val _context = MutableStateFlow<ContextUsage>(ContextUsage.Loading)
    val context: StateFlow<ContextUsage> = _context.asStateFlow()

    private var contextLoad: Job? = null

    val mentions = FileMentions(
        scope,
        list = { connection().call(DaemonMethods.ListFiles, ListFilesParams(sessionId)).files },
        search = { connection().call(DaemonMethods.SearchFiles, SearchFilesParams(sessionId, it, maxResults = MENTION_LIMIT)).files },
    )

    private val _forks = Channel<Forked>(Channel.UNLIMITED)

    /** Each session `/fork` or the session menu's Fork made, with its chosen title, for the screen to open. */
    val forks: Flow<Forked> = _forks.receiveAsFlow()

    private val _forking = MutableStateFlow(false)

    /** True while `daemon.fork_session` is in flight. */
    val forking: StateFlow<Boolean> = _forking.asStateFlow()

    private val _archived = Channel<Unit>(Channel.UNLIMITED)

    /** One item when the daemon archived this session, for the screen to close. */
    val archived: Flow<Unit> = _archived.receiveAsFlow()

    private val _rewind = MutableStateFlow<Rewind>(Rewind.Idle)

    /** The rewind sheet's progress. */
    val rewind: StateFlow<Rewind> = _rewind.asStateFlow()

    private val _rewinds = Channel<Rewound>(Channel.UNLIMITED)

    /** Each session a rewind made, for the screen to open. */
    val rewinds: Flow<Rewound> = _rewinds.receiveAsFlow()

    private val _handoffs = Channel<SpecHandoff>(Channel.UNLIMITED)

    /** Each session the daemon made for a spec approved in a new chat, for the screen to open. */
    val handoffs: Flow<SpecHandoff> = _handoffs.receiveAsFlow()

    /** True from a spec approved in a new chat until the daemon names the new session. */
    val startingNewChat: StateFlow<Boolean> =
        specHandoffs.pending.map { (machineId to sessionId) in it }.stateIn(scope, SharingStarted.Eagerly, false)

    val legacyOverrides: StateFlow<List<String>> =
        legacy.byMachine.map { it[machineId] }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _restoredDrafts = Channel<RestoredDraft>(Channel.UNLIMITED)

    /** Each draft returned to the composer, carrying its uncertain attempt identity when one applies. */
    val restoredDrafts: Flow<RestoredDraft> = _restoredDrafts.receiveAsFlow()

    val changes = ChangesController(sessionId, ::connection, scope, debug)

    private class TaskFiles(val controller: FilesController, val job: Job)

    private val filesByTask = ConcurrentHashMap<Int, TaskFiles>()

    /** The Files tab scoped to [taskId], keeping two tasks viewing one session on separate editors and restore slots. */
    fun filesFor(taskId: Int): FilesController {
        val key = taskId.coerceAtLeast(0)
        return filesByTask.computeIfAbsent(key) {
            val childJob = SupervisorJob(scope.coroutineContext.job)
            val childScope = CoroutineScope(scope.coroutineContext + childJob)
            TaskFiles(
                FilesController(sessionId, ::connection, ready = _status.map { it == ChatStatus.Ready }, scope = childScope, debug = debug),
                childJob,
            )
        }.controller
    }

    internal fun releaseFiles(taskId: Int) {
        filesByTask.remove(taskId.coerceAtLeast(0))?.job?.cancel()
    }

    internal fun fileTaskIds(): Set<Int> = filesByTask.keys.toSet()

    val files: FilesController get() = filesFor(0)

    /** The session's connection, again on each stretch of readiness, so a reconnect whose drop this missed still counts. */
    private val stretches: Flow<DaemonConnection?> = connections.map { it[machineId] }.distinctUntilChanged()
        .flatMapLatest { connection -> connection?.readyStretch?.map { connection } ?: flowOf(null) }

    val terminals = TerminalController(
        sessionId,
        connections = stretches,
        ready = combine(connections.map { it[machineId] }, _status) { connection, status -> connection.takeIf { status == ChatStatus.Ready } },
        scope = scope,
        debug = debug,
        folder = { state.value.cwd },
    )

    private val _draft = MutableStateFlow(AttachmentDraft())

    /** What the composer will send with the next message. It lives here so a rotation keeps it. */
    val draft: StateFlow<AttachmentDraft> = _draft.asStateFlow()

    private class Pick(val resolve: () -> List<PickedFile>, val release: () -> Unit)

    // One consumer takes picks in the order they were made. A coroutine per pick would race for the draft.
    private val picks = Channel<Pick>(Channel.UNLIMITED) { it.release() }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            specHandoffs.created.collect { (from, handoff) -> if (from == machineId to sessionId) _handoffs.trySend(handoff) }
        }
        scope.launch(attachContext) {
            for (pick in picks) {
                try {
                    take(pick.resolve)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    debug.record(Category.Sessions, "attachment pick failed", error = e)
                } finally {
                    pick.release()
                }
            }
        }
    }

    /** Encodes [picked] off the main thread and adds what passes to [draft]. Picks are taken in order. */
    fun attach(picked: List<PickedFile>) = attachLater { picked }

    /** As [attach], but [resolve] runs off the main thread too, since a slow provider's metadata query would block it. */
    fun attachLater(resolve: () -> List<PickedFile>) = attachLater(resolve) {}

    /** As [attachLater], and [release] runs once the pick is read, skipped, failed, or dropped with the chat. */
    fun attachLater(resolve: () -> List<PickedFile>, release: () -> Unit) {
        _draft.update { it.copy(pending = it.pending + 1) }
        // A closed channel does not hand a failed trySend to onUndeliveredElement.
        if (picks.trySend(Pick(resolve, release)).isFailure) release()
    }

    private fun take(resolve: () -> List<PickedFile>) {
        val added = mutableListOf<Attachment>()
        // Pick positions, so a file the message limits drop at the end still takes its place in the notice.
        val addedAt = mutableListOf<Int>()
        val skips = mutableListOf<IndexedValue<SkippedFile>>()
        try {
            // One file at a time, so a file of unknown size that turns out too large frees its slot for the next.
            for ((index, file) in resolve().withIndex()) {
                fun skip(reason: SkipReason) {
                    skips += IndexedValue(index, SkippedFile(file.name, reason))
                }
                val admission = admit(_draft.value.items.size + added.size, listOf(file))
                admission.skipped.files.forEach { skip(it.reason) }
                val kind = admission.accepted.singleOrNull()?.second ?: continue
                val bytes = try {
                    file.read()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    debug.record(Category.Sessions, "attachment read failed", error = e)
                    skip(SkipReason.Unsupported)
                    continue
                }
                if (bytes.size > MAX_ATTACHMENT_BYTES) {
                    skip(SkipReason.TooLarge)
                    continue
                }
                val id = UUID.randomUUID().toString()
                val attachment = when (kind) {
                    PickedKind.Image -> try {
                        encodeImage(bytes)?.let { Attachment.Image(id, it.jpeg, it.width, it.height, it.thumbnail, file.name) }
                    } catch (e: Exception) {
                        debug.record(Category.Sessions, "attachment encode failed", error = e)
                        null
                    }
                    PickedKind.Pdf -> Attachment.Document(id, file.name ?: "document.pdf", DocumentKind.Pdf, bytes)
                    PickedKind.Text -> Attachment.Document(id, file.name ?: "document.txt", DocumentKind.Text, bytes)
                }
                if (attachment == null) {
                    skip(SkipReason.Unsupported)
                } else {
                    added += attachment
                    addedAt += index
                }
            }
        } finally {
            _draft.update {
                val all = it.items + added
                val (kept, over) = fitted(all)
                val dropped = all.filterNot { item -> item in kept }
                val limited = dropped.zip(over.files) { item, file -> IndexedValue(addedAt.getOrElse(added.indexOf(item)) { -1 }, file) }
                val skipped = Skipped((skips + limited).sortedBy { s -> s.index }.map { s -> s.value })
                it.copy(items = kept, skipped = skipped.takeUnless { s -> s.none }, pending = it.pending - 1)
            }
        }
    }

    /** A change to the attachments clears the skip notice, which spoke of the set before it. */
    fun addAttachments(attachments: List<Attachment>) = _draft.update { it.copy(items = it.items + attachments, skipped = null) }

    fun removeAttachment(id: String) = _draft.update { draft ->
        val items = draft.items.filterNot { it.id == id }
        if (items.size == draft.items.size) draft else draft.copy(items = items, skipped = null)
    }

    /**
     * A refused send's attachments and skip notice go back in front of any picked since, and the limits drop the newest.
     * The notice stays in pick order, since it names its first file.
     */
    private fun restore(attachments: List<Attachment>, skipped: Skipped? = null) {
        if (attachments.isEmpty() && skipped == null) return
        _draft.update { draft ->
            val (kept, over) = fitted(attachments + draft.items.filterNot { it in attachments })
            val notice = listOfNotNull(skipped, draft.skipped, over).reduce(Skipped::plus)
            draft.copy(items = kept, skipped = notice.takeUnless { it.none })
        }
    }

    private val _missingFolder = MutableStateFlow<String?>(null)

    /**
     * A mission's folder its machine reports gone. Its orchestrator then dies on its first tool
     * call, so a resume cannot work. Null while unknown or present.
     */
    val missingFolder: StateFlow<String?> = _missingFolder.asStateFlow()

    @Volatile
    private var missionFolder: String? = null

    /** The Changes tab fetches hunks only while it shows with the app in front; otherwise refreshes are stats only. */
    fun showChanges(visible: Boolean) = changes.show(visible)

    /**
     * Desktop's git actions hand the work to the droid: a user-only marker the transcript draws as a
     * git action row, then the llm-only instructions that start the turn. False when it cannot start.
     */
    fun runGitAction(action: GitAction): Boolean {
        val diff = changes.state.value.diff ?: return false
        if (_status.value != ChatStatus.Ready || state.value.working) return false
        val prompt = gitActionPrompt(action, diff, state.value.cwd) ?: return false
        if (!gitActionInFlight.compareAndSet(false, true)) return false
        gitActionTurn.set(true)
        val id = UUID.randomUUID().toString()
        onTurnStarted()
        scope.launch {
            try {
                val started = failInto("git/$id", keep = true) {
                    val connection = connection()
                    connection.call(
                        DaemonMethods.AddUserMessage,
                        AddUserMessageParams(sessionId, gitActionMarker(action), messageId = id, skipAgentLoop = true, visibility = "user_only"),
                    )
                    // The daemon has no call that removes the marker, so a failed prompt is reported instead.
                    try {
                        connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(sessionId, prompt, visibility = "llm_only"))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw IOException("$GIT_ACTION_NOT_STARTED ${describe(e)}", e)
                    }
                    // Working only flips when the daemon's events arrive, so the guard holds until then.
                    withTimeoutOrNull(TURN_START_TIMEOUT_MS) { session.first { it.working } }
                }
                if (!started) gitActionTurn.set(false)
            } finally {
                gitActionInFlight.set(false)
            }
        }
        return true
    }

    private val gitActionInFlight = AtomicBoolean(false)
    private val gitActionTurn = AtomicBoolean(false)

    /** PR links the droid has written, null until the first load, whose links count as shown even when it lands mid-turn. */
    @Volatile
    private var shownLinks: Set<String>? = null

    private fun pullRequestLinksIn(items: List<TranscriptItem>) =
        items.filterIsInstance<TranscriptItem.AssistantText>().flatMapTo(mutableSetOf()) { pullRequestLinks(it.text) }

    private fun newPullRequestLink(): Boolean {
        val links = pullRequestLinksIn(session.value.items)
        val shown = shownLinks.orEmpty()
        shownLinks = links + shown
        return !shown.containsAll(links)
    }

    fun retry() = retries.update { it + 1 }

    fun discardFirstTurn(attempt: String): Boolean = onDiscardFirstTurn(attempt)

    /**
     * Runs a built-in typed as the draft's first word. Anything else goes out as a message, since the
     * machine resolves custom commands and skills itself. When [firstTurnAttempt] is set, sending goes
     * through the durable first-turn retry path under that attempt id. When [retryAttempt] is set,
     * resending an unchanged restored draft reuses its original messageId.
     */
    fun submit(text: String, firstTurnAttempt: String? = null, retryAttempt: RetryAttempt? = null): Submitted {
        val call = builtInCall(text) ?: return if (firstTurnAttempt != null) {
            sendFirstTurnRetry(firstTurnAttempt, text)
        } else {
            sendDraft(text, retryAttempt)
        }
        if (_status.value != ChatStatus.Ready) return Submitted.NotSent
        when (call.action) {
            BuiltInAction.Compress -> if (!compress(call.args)) return Submitted.NotSent
            BuiltInAction.Context -> {
                loadContext()
                return Submitted.OpenContext
            }
            BuiltInAction.Rename -> {
                if (call.args.isEmpty()) return Submitted.NeedsTitle
                rename(call.args)
            }
            BuiltInAction.Fork -> fork()
        }
        return Submitted.Sent
    }

    /** Retries a recovered first turn shown outside the composer without taking the user's current draft or attachments. */
    fun retryFirstTurn(attempt: String, text: String): Submitted {
        if (_status.value != ChatStatus.Ready) return Submitted.NotSent
        val message = text.trim()
        if (message.isEmpty()) return Submitted.NotSent
        return when (onRetryFirstTurn(attempt, message, emptyList())) {
            RetryStart.Started -> Submitted.Sent
            RetryStart.SaveFailed -> Submitted.SaveFailed
            RetryStart.NotReady -> Submitted.NotSent
        }
    }

    private fun sendFirstTurnRetry(attempt: String, text: String): Submitted {
        val message = text.trim()
        if (_status.value != ChatStatus.Ready) return Submitted.NotSent
        var held = false
        val taken = _draft.getAndUpdate {
            held = it.pending > 0 || !fitsFrame(text, it.items) || (message.isEmpty() && it.items.isEmpty())
            if (held) it else AttachmentDraft()
        }
        if (held) return Submitted.NotSent
        val attachments = taken.items
        return when (onRetryFirstTurn(attempt, message, attachments)) {
            RetryStart.Started -> Submitted.Sent
            RetryStart.SaveFailed -> {
                restore(attachments, taken.skipped)
                Submitted.SaveFailed
            }
            RetryStart.NotReady -> {
                restore(attachments, taken.skipped)
                Submitted.NotSent
            }
        }
    }

    /**
     * The draft leaves before the send goes out, so a quick refusal puts it back rather than racing the clear.
     * A message too long for one frame stays, as the daemon would drop the connection with it.
     */
    private fun sendDraft(text: String, retryAttempt: RetryAttempt? = null): Submitted {
        val message = text.trim()
        var held = false
        val taken = _draft.getAndUpdate {
            held = it.pending > 0 || !fitsFrame(text, it.items) || (message.isEmpty() && it.items.isEmpty())
            if (held) it else AttachmentDraft()
        }
        if (held) return Submitted.NotSent
        val attachments = taken.items
        val sent = if (firstTurn.value != null && onSendReplacement != null) {
            onSendReplacement(message, attachments, taken.skipped, retryAttempt)
        } else {
            post(text, attachments, retry = retryAttempt) { unsent, _, attempt ->
                restoreDraft(RestoredDraft(unsent, attachments, taken.skipped, attempt))
            } != null
        }
        if (sent) return Submitted.Sent
        restore(attachments, taken.skipped)
        return Submitted.NotSent
    }

    /** False while an earlier `/compress` runs or its count has not been shown yet. */
    private fun compress(instructions: String): Boolean {
        if (!_compaction.compareAndSet(Compaction.Idle, Compaction.Running)) return false
        onTurnStarted()
        scope.launch {
            var removed: Int? = null
            try {
                failInto("compress/${UUID.randomUUID()}", keep = true) {
                    removed = connection().call(DaemonMethods.CompactSession, CompactSessionParams(sessionId, instructions.ifEmpty { null }), COMPACT_TIMEOUT).removedCount
                }
            } finally {
                _compaction.value = removed?.let { Compaction.Done(it) } ?: Compaction.Idle
            }
        }
        return true
    }

    /** `daemon.rename_session`. A refusal shows as an error row in the transcript. */
    fun rename(title: String) {
        scope.launch {
            failInto("rename/${UUID.randomUUID()}", keep = true) {
                val renamed = connection().call(DaemonMethods.RenameSession, RenameSessionParams(sessionId, title)).success
                if (!renamed) throw IllegalStateException(FAILED_TO_RENAME)
                session.update { it.copy(title = title) }
                onRenamed(title)
            }
        }
    }

    /**
     * Without a title the daemon gives the copy this session's, so the two read the same on Home (measured, droid 1.4.1).
     * [onForked] runs before [_forks] emits so navigating away and closing this controller cannot cancel it.
     */
    fun fork(title: String = forkTitle(session.value.title)) {
        if (_forking.getAndUpdate { true }) return
        scope.launch {
            try {
                failInto("fork/${UUID.randomUUID()}", keep = true) {
                    val created = connection().call(DaemonMethods.ForkSession, ForkSessionParams(sessionId, title)).newSessionId
                    onForked(created, title, session.value.cwd)
                    _forks.send(Forked(created, title))
                }
            } finally {
                _forking.value = false
            }
        }
    }

    /**
     * Desktop's rewind: `daemon.execute_rewind` with no files, so changed files stay as they are, into a
     * session under this one's title. The daemon leaves this session as it was, so it is archived. An
     * archive the daemon refuses, or a compaction that started meanwhile, leaves it listed.
     * False, sending nothing, unless the session is loaded and idle with no compaction running,
     * [message] has been echoed, and no rewind runs.
     */
    fun rewind(message: TranscriptItem.UserMessage): Boolean {
        // An in-place compaction sends no working state, so it is checked on its own.
        if (message.pending || _status.value != ChatStatus.Ready || session.value.working || _compaction.value == Compaction.Running) return false
        if (_rewind.getAndUpdate { if (it == Rewind.Running) it else Rewind.Running } == Rewind.Running) return false
        scope.launch {
            try {
                val connection = connection()
                val title = session.value.title?.takeIf { it.isNotBlank() } ?: UNTITLED
                val created = connection.call(DaemonMethods.ExecuteRewind, ExecuteRewindParams(sessionId, message.key, forkTitle = title)).newSessionId
                // Desktop archives with force. Without it the daemon refuses a session whose turn runs
                // (-32006), which the cached working state cannot rule out once a reconnect delays the call.
                if (_compaction.value != Compaction.Running) {
                    optional("archive_session") { connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(sessionId)) }
                        ?.takeIf { it.success }
                        ?.let { onArchived(it.archivedAt) }
                }
                _rewind.value = Rewind.Idle
                _rewinds.send(Rewound(created, message.text))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "execute_rewind failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                _rewind.value = Rewind.Failed(describe(e))
            }
        }
        return true
    }

    fun dismissRewindFailure() {
        _rewind.update { if (it is Rewind.Failed) Rewind.Idle else it }
    }

    /** Puts [text] in the composer, as a refused send does. */
    fun prefill(text: String) {
        _restoredDrafts.trySend(RestoredDraft(text))
    }

    /** Ends the session's unanswered retry slot if it still holds [messageId], e.g. when the user clears a restored draft. */
    fun discardRetry(messageId: String) {
        unanswered.clearIfPending(messageId)
    }

    /**
     * `daemon.archive_session` without `force`, so the daemon refuses a session whose turn is still
     * running, and the refusal shows in the transcript.
     */
    fun archive() {
        scope.launch {
            failInto("archive/${UUID.randomUUID()}", keep = true) {
                val result = connection().call(DaemonMethods.ArchiveSession, ArchiveSessionParams(sessionId))
                if (!result.success) throw IllegalStateException(FAILED_TO_ARCHIVE)
                onArchived(result.archivedAt)
                _archived.send(Unit)
            }
        }
    }

    /** The machine's droid version from `daemon.connection_status`, null until it arrives. */
    val daemonVersion: StateFlow<String?> = connections
        .map { it[machineId] }
        .distinctUntilChanged()
        .flatMapLatest { it?.connectionStatus ?: flowOf(null) }
        .map { it?.droidCLIVersion }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Called once the screen has shown [done], so a recreated screen does not show it again. */
    fun acknowledgeCompaction(done: Compaction.Done) {
        _compaction.compareAndSet(done, Compaction.Idle)
    }

    fun loadContext() {
        contextLoad?.cancel()
        _context.value = ContextUsage.Loading
        contextLoad = scope.launch {
            val breakdown = optional("get_context_breakdown") { connection().call(DaemonMethods.GetContextBreakdown, SessionIdParams(sessionId)) }
            _context.value = breakdown?.let { ContextUsage.Loaded(it) } ?: ContextUsage.Failed
        }
    }

    /** False, changing nothing, unless the session is [ChatStatus.Ready] and there is text or an attachment. */
    fun send(text: String, attachments: List<Attachment> = emptyList()): Boolean =
        post(text, attachments) { unsent, _, attempt ->
            restoreDraft(RestoredDraft(unsent, attachments, retry = attempt))
        } != null

    /** As [send], but a refusal goes to [onRefused] with the daemon's reason instead of back to the composer. */
    fun send(text: String, attachments: List<Attachment> = emptyList(), onRefused: (text: String, reason: String) -> Unit): Boolean =
        post(text, attachments, onRefused = { unsent, reason, _ -> onRefused(unsent, reason) }) != null

    /** As [send], but null when nothing went out, else how the daemon answered. [messageId] names a durable first turn. */
    private fun post(
        text: String,
        attachments: List<Attachment>,
        messageId: String? = null,
        retry: RetryAttempt? = null,
        beforeSend: () -> Boolean = { true },
        onRefused: (text: String, reason: String, retry: RetryAttempt?) -> Unit,
    ): Deferred<SendOutcome>? {
        val message = text.trim()
        if (message.isEmpty() && attachments.isEmpty() || _status.value != ChatStatus.Ready) return null
        val images = imageSources(attachments)
        val files = fileSources(attachments)
        val fingerprint = sendFingerprint(message, images, files)
        val durable = messageId != null
        val claim = if (durable) {
            unanswered.endRetry()
            null
        } else {
            unanswered.claim(fingerprint)
        }
        val earlier = retry?.takeIf { it.fingerprint == fingerprint }?.messageId ?: claim?.reusedMessageId
        val id = messageId ?: earlier ?: UUID.randomUUID().toString()
        if (durable || earlier != null) {
            synchronized(settingsLock) {
                failedSends = failedSends.filterNot { it.key == "error/$id" }
                session.update { state ->
                    state.copy(
                        items = state.items.filterNot { it.key == "error/$id" || (it is TranscriptItem.UserMessage && it.pending && it.key == id) },
                    )
                }
            }
            // Durable sends confirm delivery only from the daemon, never from local state.
            if (!durable && session.value.let { state ->
                state.items.any { it.key == id && (it !is TranscriptItem.UserMessage || !it.pending) } || state.queued.any { it.id == id }
            }) {
                return CompletableDeferred(SendOutcome.Delivered)
            }
        }
        val requestId = UUID.randomUUID().toString()
        val shownFiles = attachments.filterIsInstance<Attachment.Document>().map { MessageFile(it.name, it.kind.mediaType) }
        ownSends[requestId] = OwnSend(id, attachments)
        session.update { sent(it, id, message, images.map { MessageImage(it.data, it.mediaType) }, shownFiles, requestId) }
        onTurnStarted()
        val params = AddUserMessageParams(sessionId, message, messageId = id, images = images.ifEmpty { null }, files = files.ifEmpty { null })
        return scope.async {
            if (!beforeSend()) {
                ownSends.remove(requestId)
                session.update { state ->
                    state.copy(
                        items = state.items.filterNot { it is TranscriptItem.UserMessage && it.pending && it.key == id },
                        queued = state.queued.filterNot { it.id == id },
                    )
                }
                return@async SendOutcome.Cancelled
            }
            var reason = ""
            var answered = true
            var pending: UnansweredSlot.Pending? = null
            val delivered = failInto(id, keep = true) {
                try {
                    connection().call(DaemonMethods.AddUserMessage, params, requestId = requestId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reason = describe(e)
                    // Without an answer the daemon may have taken it, and it admits a messageId only once.
                    if (e !is DaemonError) {
                        answered = false
                        pending = claim?.recordUnanswered(id)
                    }
                    throw e
                }
            }
            if (delivered) return@async SendOutcome.Delivered
            ownSends.remove(requestId)
            val attempt = if (answered) null else RetryAttempt(id, fingerprint)
            onRefused(message, reason, attempt)
            if (attempt == null) SendOutcome.Refused(reason) else SendOutcome.Unanswered(reason, attempt, pending)
        }
    }

    /**
     * Sends a mission's [text] once its folder is checked, since an orchestrator in a folder its
     * machine reports gone dies on its first tool call. A check that cannot run does not hold it.
     */
    fun resume(text: String, onRefused: (reason: String) -> Unit): Boolean {
        val folder = missionFolder
        if (folder == null || _status.value != ChatStatus.Ready) return send(text) { _, reason -> onRefused(reason) }
        // Taken before the folder check, which the user may not wait out in the app.
        onTurnStarted()
        scope.launch {
            val connection = connections.value[machineId]
            if (connection != null && checkFolder(connection, folder) == false) {
                onRefused("")
                return@launch
            }
            if (!send(text) { _, reason -> onRefused(reason) }) onRefused("The machine is not connected.")
        }
        return true
    }

    private suspend fun checkFolder(connection: DaemonConnection, folder: String): Boolean? {
        val exists = folderExists(connection, folder, debug) ?: return null
        _missingFolder.value = if (exists) null else folder
        return exists
    }

    /**
     * This phone's interrupts until their answer passes in the event stream. The daemon drains the
     * queue before it answers, so a drain that comes while one is listed is this phone's Stop.
     */
    private val interrupts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun stop() {
        if (_status.value != ChatStatus.Ready) return
        val requestId = UUID.randomUUID().toString()
        scope.launch {
            failInto("interrupt/$requestId") {
                val connection = connection()
                // Listed only once the call is sure to publish the mark that takes it off again.
                interrupts += requestId
                connection.callMarked(DaemonMethods.InterruptSession, SessionIdParams(sessionId), sessionId, requestId = requestId)
            }
        }
    }

    private class OwnSend(val messageId: String, val attachments: List<Attachment>)

    /**
     * This phone's sends by the JSON-RPC id they went out with, until the daemon echoes, drains, or
     * hands them back. A send can wait in the daemon's queue while the phone still shows it as a
     * pending bubble, since the turn's working state may not have arrived yet.
     */
    private val ownSends = ConcurrentHashMap<String, OwnSend>()

    // A Stop from this phone gives back every message it drained, matching the CLI rule for a remote session.
    private fun applyQueuedDiscard(event: SessionEvent.QueuedMessagesDiscarded) {
        giveBack(event.drained, if (interrupts.isNotEmpty()) event.handedBack else emptyList())
        session.update { reduce(it, event) }
    }

    private fun applyQueuedHandBack(event: SessionEvent.QueuedMessageHandedBack) {
        val back = SessionEvent.DiscardedMessage(event.requestId, event.text)
        giveBack(listOf(event.requestId), listOfNotNull(back.takeIf { ownSends.containsKey(event.requestId) }))
        session.update { reduce(it, event) }
    }

    private fun giveBack(left: List<String>, returned: List<SessionEvent.DiscardedMessage>) {
        val mine = left.mapNotNull { id -> ownSends.remove(id)?.let { id to it } }.toMap()
        val texts = returned.map { it.text }.filter { it.isNotBlank() }
        restoreDraft(
            RestoredDraft(
                text = texts.joinToString("\n\n"),
                attachments = returned.flatMap { mine[it.requestId]?.attachments.orEmpty() },
            ),
        )
        val bubbles = mine.values.map { it.messageId }.toSet()
        if (bubbles.isNotEmpty()) {
            session.update { state -> state.copy(items = state.items.filterNot { it is TranscriptItem.UserMessage && it.pending && it.key in bubbles }) }
        }
    }

    fun setModel(model: ModelInfo) {
        val settings = session.value.settings ?: return
        updateSettings(UpdateSessionSettingsParams(sessionId, modelId = model.id, reasoningEffort = modelChange(settings, model)))
    }

    fun keepLegacy(model: ModelInfo) {
        connections.value[machineId]?.let { legacy.keep(machineId, it, model.id) }
        setModel(model)
    }

    /** The reasoning meter's tap: the current model's next effort. */
    fun cycleReasoningEffort() {
        val settings = session.value.settings ?: return
        val model = _models.value.firstOrNull { it.id == settings.modelId } ?: return
        val next = nextEffort(settings.reasoningEffort, model.supportedReasoningEfforts) ?: return
        if (next != settings.reasoningEffort) updateSettings(UpdateSessionSettingsParams(sessionId, reasoningEffort = next))
    }

    fun setAutonomy(level: String) = updateSettings(UpdateSessionSettingsParams(sessionId, autonomyLevel = level))

    /** [MODE_NORMAL] or [MODE_SPEC]. */
    fun setInteractionMode(mode: String) = updateSettings(UpdateSessionSettingsParams(sessionId, interactionMode = mode))

    /**
     * An answer that asks the daemon for a new session carries a fresh `specHandoffId`, which the
     * daemon echoes in `spec_handoff_session_created`, so the session it names is the one this
     * phone asked for.
     */
    fun answer(requestId: String, answer: PermissionAnswer): Boolean {
        if (answer.clientStartsHandoffSession != true) return broker.answer(machineId, requestId, answer)
        val handoffId = specHandoffs.ask(machineId, sessionId)
        return broker.answer(machineId, requestId, answer.copy(specHandoffId = handoffId)).also { sent ->
            if (!sent) specHandoffs.forget(machineId, sessionId, handoffId)
        }
    }

    /**
     * Sends [text] once the session has loaded, for the first message of a session New session or a
     * spec handoff made. A failed load or a refusal puts it in the composer instead, as any refused
     * send does. [onSettled] hears whether the daemon took it once it has answered.
     */
    fun sendWhenReady(text: String, onSettled: (delivered: Boolean) -> Unit = {}) {
        scope.launch {
            val ready = _status.first { it == ChatStatus.Ready || it is ChatStatus.Failed } == ChatStatus.Ready
            // A reconnect can leave Ready between that check and send's own, and send then refuses silently.
            val sending = if (ready) post(text, emptyList()) { message, _, attempt ->
                restoreDraft(RestoredDraft(message, retry = attempt))
            } else null
            if (sending == null) restoreDraft(RestoredDraft(text))
            onSettled(sending?.await() == SendOutcome.Delivered)
        }
    }

    /**
     * Sends New session's first message as [messageId] once the session has loaded, waiting at most [wait] for that. Nothing goes
     * to the composer, since the caller keeps the message. [onSending] persists Delivering and checks the epoch before sending;
     * [beforeSend] re-checks the epoch inside the launched coroutine right before the RPC.
     */
    internal suspend fun deliverFirst(
        text: String,
        messageId: String,
        wait: Duration,
        onSending: () -> DeliverGate,
        beforeSend: () -> Boolean = { true },
    ): SendOutcome {
        val loaded = withTimeoutOrNull(wait) { _status.first { it == ChatStatus.Ready || it is ChatStatus.Failed } }
            ?: return SendOutcome.Refused("The session did not load.")
        if (loaded is ChatStatus.Failed) return SendOutcome.Refused(loaded.message)
        return when (onSending()) {
            DeliverGate.Cancelled -> SendOutcome.Cancelled
            DeliverGate.SaveFailed -> SendOutcome.Refused(ChatSessions.SAVE_FAILED)
            DeliverGate.Proceed -> post(text, emptyList(), messageId, beforeSend = beforeSend) { _, _, _ -> }?.await()
                ?: SendOutcome.Refused("The machine is not connected.")
        }
    }

    internal fun postDurable(
        text: String,
        attachments: List<Attachment>,
        messageId: String,
        beforeSend: () -> Boolean,
    ): Deferred<SendOutcome>? = post(text, attachments, messageId, beforeSend = beforeSend) { _, _, _ -> }

    internal fun postOrdinary(
        text: String,
        attachments: List<Attachment>,
        retry: RetryAttempt? = null,
        beforeSend: () -> Boolean,
    ): Deferred<SendOutcome>? = post(text, attachments, retry = retry, beforeSend = beforeSend) { _, _, _ -> }

    internal fun restoreDraft(draft: RestoredDraft) {
        restore(draft.attachments, draft.skipped)
        if (draft.text.isNotEmpty() || draft.retry != null) {
            _restoredDrafts.trySend(draft)
        }
    }

    internal fun restoreAttachments(attachments: List<Attachment>, skipped: Skipped? = null) = restore(attachments, skipped)

    internal fun noteUnverified(messageId: String, message: String) = synchronized(settingsLock) {
        val current = session.value
        if (current.items.any { it.key == messageId } || current.queued.any { it.id == messageId }) return@synchronized
        val error = TranscriptItem.Error("error/$messageId", message)
        failedSends = failedSends.filterNot { it.key == error.key } + error
        session.update { state -> state.copy(items = state.items.filterNot { it.key == error.key } + error) }
    }

    fun answer(requestId: String, answer: AskUserAnswer) = broker.answer(machineId, requestId, answer)

    fun close() {
        scope.cancel()
        // Releases the picks still queued; one being read releases when its read ends.
        picks.cancel()
    }

    /**
     * Shown at once, so a second tap on a cycling chip steps from the new value. The settings shown
     * are the daemon's plus every tap it has not answered yet, in tap order, so a refusal drops only
     * its own tap. Callers read [session], since [state] trails it by a dispatch and a quick second
     * tap would repeat the first. A tap while the session is not Ready sends nothing.
     */
    private fun updateSettings(params: UpdateSessionSettingsParams) {
        synchronized(settingsLock) {
            if (confirmedSettings == null || _status.value != ChatStatus.Ready) return
            pendingSettings.addLast(params)
            showSettings()
        }
        settingsUpdates.trySend(params)
    }

    private val settingsLock = Any()

    // What the daemon has accepted: load_session, settings_updated, and answered taps.
    private var confirmedSettings: SessionSettings? = null

    // The single sender answers taps in order, so the head is always the one in flight.
    private val pendingSettings = ArrayDeque<UpdateSessionSettingsParams>()

    /** Call with [settingsLock] held. */
    private fun shownSettingsLocked(): SessionSettings? =
        pendingSettings.fold(confirmedSettings) { settings, params -> settings?.applying(params) }

    /** Call with [settingsLock] held. */
    private fun showSettings() {
        val shown = shownSettingsLocked()
        session.update { it.copy(settings = shown) }
    }

    private fun answered(accepted: Boolean) = synchronized(settingsLock) {
        val params = pendingSettings.removeFirst()
        if (accepted) confirmedSettings = confirmedSettings?.applying(params)
        showSettings()
    }

    private fun confirmSettings(patch: SessionEvent.SettingsPatch) = synchronized(settingsLock) {
        confirmedSettings = confirmedSettings?.let { merge(it, patch) }
        showSettings()
    }

    // One sender, so quick taps reach the daemon in the order they were made and the last one wins.
    private val settingsUpdates = Channel<UpdateSessionSettingsParams>(Channel.UNLIMITED).also { updates ->
        scope.launch {
            for (params in updates) {
                failInto("settings/${UUID.randomUUID()}") {
                    try {
                        connection().call(DaemonMethods.UpdateSessionSettings, params)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        answered(accepted = false)
                        throw e
                    }
                    answered(accepted = true)
                }
            }
        }
    }

    private suspend fun <T> optional(what: String, block: suspend () -> T): T? = optionalCall(what, debug, block)

    private fun connection(): DaemonConnection = connections.value[machineId] ?: throw IOException("The machine is not connected.")

    /** [keep] carries the error row over later reloads. False when [block] failed. */
    private suspend fun failInto(id: String, keep: Boolean = false, block: suspend () -> Unit): Boolean {
        try {
            block()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = describe(e)
            debug.record(Category.Sessions, "chat call failed", data = buildJsonObject { put("message", message) }, error = e)
            synchronized(settingsLock) {
                if (keep) failedSends = failedSends.filterNot { it.key == "error/$id" } + TranscriptItem.Error("error/$id", message)
                session.update { unsent(it, id, message) }
            }
            return false
        }
    }

    /** [events] is the connection's events for this session, and outlives the attachment, so a drain it did not get to reaches the next one. */
    private suspend fun attach(connection: DaemonConnection, events: SessionEvents) = coroutineScope {
        _status.value = ChatStatus.Loading
        // The model list does not depend on the session, and a long session can take a minute to
        // load, so it is fetched alongside and the model chip has its name when the settings arrive.
        if (_models.value.isEmpty()) {
            launch { _models.value = listModels(connection, debug) ?: return@launch }
        }
        // Desktop may have kept a legacy model while this phone was away.
        launch { legacy.load(machineId, connection) }
        // Owned before load_session goes out, since the sheet turns editable at the load's echo. A change
        // that already holds it goes out first, so the echo and the put back carry it.
        val outcome = CompletableDeferred<LoadOutcome?>()
        val turnTaken = CompletableDeferred<Unit>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            missionSettingsTurn(connections, machineId, sessionId).withLock {
                turnTaken.complete(Unit)
                val load = try {
                    outcome.await()
                } catch (e: CancellationException) {
                    // A close after the load answered still owes what the daemon dropped, so the next load puts it back.
                    if (outcome.isCompleted) outcome.getCompleted()?.let { owe(connection, it) }
                    throw e
                } ?: return@withLock
                putBackSettings(connection, owe(connection, load) ?: return@withLock)
            }
        }
        turnTaken.await()
        val started = System.nanoTime()
        val (handoffBeforeLoad, marked) = try {
            val credential = credentials.freshCredential(forceRefresh = false) ?: throw IOException("You are signed out.")
            specHandoffs.pending.value[machineId to sessionId] to
                connection.callMarked(DaemonMethods.LoadSession, LoadSessionParams(sessionId, credential.bearer, messageLimit = messageLimit), sessionId, loadTimeout)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debug.record(Category.Sessions, "load_session failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            val gone = e is DaemonError && e.code == DaemonError.ENTITY_NOT_FOUND
            sessionGone(connection, sessionId).value = describe(e).takeIf { gone }
            _status.value = ChatStatus.Failed(describe(e), gone)
            outcome.complete(null)
            settleUntilCancelled(events)
        }
        val loaded = marked.result
        val fresh = initialState(loaded)
        val olderPlanNeeded = fresh.settledPlan == null && loaded.hasOlderMessages
        // Sends the snapshot no longer queues are done, once the events before its mark have given back any drain.
        val settled = ownSends.keys - fresh.queued.mapNotNull { it.requestId }.toSet()
        // A send whose answer was lost and that the reload shows went through, so its error goes.
        val through = fresh.items.mapTo(HashSet()) { "error/${it.key}" } + fresh.queued.map { "error/${it.id}" }
        synchronized(settingsLock) {
            confirmedSettings = loaded.settings
            val kept = failedSends.filterNot { it.key in through }
            val items = keptInPlace(session.value.items, fresh.items, kept, wholeHistory = !loaded.hasOlderMessages)
            failedSends = kept.filter { it in items }
            val shown = shownSettingsLocked()
            session.update { current ->
                fresh.copy(
                    items = items,
                    settings = shown,
                    mcpServers = current.mcpServers,
                    turnsEnded = current.turnsEnded,
                    olderPlan = current.settledPlan.takeIf { olderPlanNeeded },
                )
            }
        }
        if (shownLinks == null) shownLinks = pullRequestLinksIn(fresh.items)
        sessionGone(connection, sessionId).value = null
        _status.value = ChatStatus.Ready
        debug.record(Category.Sessions, "load_session ok", data = buildJsonObject {
            put("messages", loaded.session.messages.size)
            put("ms", (System.nanoTime() - started) / 1_000_000)
            put("workingState", loaded.workingState)
            put("pendingPermissions", loaded.pendingPermissions.size)
        })
        if (olderPlanNeeded) {
            launch {
                val found = optional("get_session_messages") { olderPlan(connection, loaded.session.messages) } ?: return@launch
                session.update { it.copy(olderPlan = found) }
            }
        }
        // Skills can change while disconnected, and no event reports them, so every connection asks again.
        launch { _skills.value = optional("list_skills") { connection.call(DaemonMethods.ListSkills, SessionIdParams(sessionId)).skills } ?: return@launch }
        if (_commands.value == null) {
            launch { _commands.value = optional("list_commands") { connection.call(DaemonMethods.ListCommands, SessionIdParams(sessionId)).commands }.orEmpty() }
        }
        val folder = loaded.mission?.let { it.workingDirectory ?: loaded.cwd }
        missionFolder = folder
        if (folder != null) launch { checkFolder(connection, folder) }
        var mcp: SessionEvent.McpStatusChanged? = null
        var missionSettings: MissionSettings? = null
        while (!handleBeforeLoad(events.next(), stopAt = marked.requestId, onMcp = { mcp = it }, onMissionSettings = { missionSettings = it })) Unit
        ownSends.keys.removeAll(settled)
        // Only a handoff already pending when this load started can have been lost with the old socket.
        if (!fresh.working && handoffBeforeLoad != null) specHandoffs.forget(machineId, sessionId, handoffBeforeLoad)
        mcp?.let { status -> session.update { reduce(it, status) } }
        // Before a mission's proposal is accepted, load_session echoes its settings, answers without
        // them, then drops them to the user's defaults, so the echoed values go back. A plain chat
        // that was ever sent mission settings echoes them on load too, so only an orchestrator's go back.
        outcome.complete(LoadOutcome(dropped = isMission(loaded.settings) && loaded.settings.missionSettings == null, echoed = missionSettings))
        while (true) applyLive(events.next())
    }

    /**
     * A failed load's events. Nothing else reads them until a retry, the next stretch, or another
     * connection cancels this, so what the next snapshot cannot show still lands.
     */
    private suspend fun settleUntilCancelled(events: SessionEvents): Nothing {
        while (true) handleBeforeLoad(events.next(), onMcp = { status -> session.update { reduce(it, status) } })
    }

    private fun handleBeforeLoad(
        event: SessionEvent,
        stopAt: String? = null,
        onMcp: (SessionEvent.McpStatusChanged) -> Unit,
        onMissionSettings: (MissionSettings) -> Unit = {},
    ): Boolean = when (val decision = classifyBeforeLoad(event)) {
        BeforeLoad.Skip -> false
        is BeforeLoad.Mark -> if (decision.requestId == stopAt) {
            true
        } else {
            interrupts -= decision.requestId
            false
        }
        is BeforeLoad.QueuedDiscard -> {
            applyQueuedDiscard(decision.event)
            false
        }
        is BeforeLoad.QueuedHandBack -> {
            applyQueuedHandBack(decision.event)
            false
        }
        is BeforeLoad.SpecHandoff -> {
            specHandoffs.report(machineId, decision.event)
            false
        }
        is BeforeLoad.McpStatus -> {
            onMcp(decision.event)
            false
        }
        is BeforeLoad.MissionSettingsEcho -> {
            onMissionSettings(decision.settings)
            false
        }
    }

    private fun applyLive(event: SessionEvent): Unit = when (event) {
        is SessionEvent.SettingsUpdated -> confirmSettings(event.settings)
        is SessionEvent.SpecHandoffSessionCreated -> specHandoffs.report(machineId, event)
        is SessionEvent.ResponseMark -> {
            interrupts -= event.requestId
        }
        is SessionEvent.QueuedMessagesDiscarded -> applyQueuedDiscard(event)
        is SessionEvent.QueuedMessageHandedBack -> applyQueuedHandBack(event)
        is SessionEvent.AgentTurnCompleted -> {
            specHandoffs.ended(machineId, sessionId)
            session.update { reduce(it, event) }
        }
        is SessionEvent.CreateMessage -> {
            event.message.string("id")?.let { id -> ownSends.values.removeIf { it.messageId == id } }
            session.update { reduce(it, event) }
        }
        is SessionEvent.AssistantTextDelta,
        is SessionEvent.AssistantTextComplete,
        is SessionEvent.AssistantMessageRetracted,
        is SessionEvent.ThinkingTextDelta,
        is SessionEvent.ThinkingTextComplete,
        is SessionEvent.ToolCall,
        is SessionEvent.ToolExecutionPhaseChanged,
        is SessionEvent.ToolResult,
        is SessionEvent.WorkingStateChanged,
        is SessionEvent.TitleUpdated,
        is SessionEvent.McpStatusChanged,
        is SessionEvent.DroidError,
        is SessionEvent.MissionStateChanged,
        is SessionEvent.MissionFeaturesChanged,
        is SessionEvent.MissionProgressChanged,
        is SessionEvent.MissionWorkerStarted,
        is SessionEvent.MissionWorkerCompleted,
        -> session.update { reduce(it, event) }
        is SessionEvent.ToolProgressUpdate,
        is SessionEvent.PermissionResolved,
        is SessionEvent.TokenUsageChanged,
        is SessionEvent.TerminalData,
        is SessionEvent.TerminalExit,
        is SessionEvent.ArchiveStateChanged,
        is SessionEvent.MissionHeartbeat,
        is PermissionRequest,
        is AskUserRequest,
        is SessionEvent.Unknown,
        -> Unit
    }

    /** Reads back from the oldest of [loaded], newest first, for the latest TodoWrite that did not fail. */
    private suspend fun olderPlan(connection: DaemonConnection, loaded: List<JsonObject>): List<PlanStep>? {
        var cursor = loaded.firstOrNull()?.string("id") ?: return null
        val (errors, successes) = loaded.flatMap(::toolResults).partition { it.third }
        val failed = errors.mapTo(mutableSetOf()) { it.first }
        val succeeded = successes.mapTo(mutableSetOf()) { it.first }
        repeat(OLDER_PLAN_PAGES) {
            val page = connection.call(DaemonMethods.GetSessionMessages, GetSessionMessagesParams(sessionId, limit = OLDER_PLAN_PAGE, cursor = cursor))
            latestPlan(page.messages, failed, succeeded)?.let { return it }
            cursor = page.nextCursor?.takeIf { page.hasMore } ?: return null
        }
        return null
    }

    /**
     * Records what [load] leaves owed, and returns it. Called only with the turn held, so a change
     * cannot land between this and the put back.
     */
    private fun owe(connection: DaemonConnection, load: LoadOutcome): MissionSettings? {
        // After a drop the next echo carries the defaults, so values a cut off put back still owes win over it.
        val values = if (load.dropped) owed ?: load.echoed else null
        owed = values
        if (!load.dropped) missionSettingsLost(connection, sessionId).value = null
        return values
    }

    private var owed: MissionSettings?
        get() = owedMissionSettings(connections, machineId, sessionId)
        set(value) {
            oweMissionSettings(connections, machineId, sessionId, value)
        }

    /**
     * Tries [values] [PUT_BACK_TRIES] times. One the connection cut off stays [owed] for the next
     * load; one refused while the connection stays up is given up, so the sheet shows the defaults.
     */
    private suspend fun putBackSettings(connection: DaemonConnection, values: MissionSettings) {
        var failure: Exception? = null
        repeat(PUT_BACK_TRIES) { attempt ->
            if (attempt > 0) delay(PUT_BACK_RETRY)
            try {
                connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(sessionId, missionSettings = values))
                owed = null
                missionSettingsLost(connection, sessionId).value = null
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "mission settings put back failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                failure = e
            }
        }
        if (connection.state.value !is ConnectionState.Ready) return
        owed = null
        missionSettingsLost(connection, sessionId).value = MissionSettingsLoss(describe(checkNotNull(failure)))
    }

    // Last in the class: a load on another thread can answer before the constructor returns, and every field it touches must be set by then.
    init {
        scope.launch {
            // The map leaves a connection out while its socket is down and shows the same one again after the reconnect.
            val shown = connections.map { it[machineId] }.distinctUntilChanged()
            shown.filterNotNull().distinctUntilChanged().collectLatest { connection ->
                coroutineScope {
                    // The marks of interrupts sent on another connection come on its events, which no one reads now.
                    interrupts.clear()
                    // Kept across drops, so a drain one attachment did not get to reaches the next. Subscribed before any
                    // load_session goes out, so no event after its answer is lost.
                    val events = SessionEvents()
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        connection.events.collect { if (it.sessionId == sessionId) events.add(it) }
                    }
                    // The stretch is read rather than taken from combine, since its count can reach combine after the map shows the connection.
                    combine(shown, connection.readyStretch, retries) { current, _, retry -> if (current === connection) connection.readyStretch.value to retry else null }
                        .distinctUntilChanged()
                        .collectLatest { stretch -> if (stretch == null) _status.value = ChatStatus.Connecting else attach(connection, events) }
                }
            }
        }
        // A turn that ends may have changed the working tree, so the Changes panel and its chip catch up.
        scope.launch {
            combine(_status, session.map { it.working to it.turnsEnded }) { status, (working, ended) -> (status == ChatStatus.Ready && !working) to ended }
                .distinctUntilChanged()
                .collect { (settled) ->
                    if (!settled) return@collect
                    if (newPullRequestLink()) changes.transcriptLinked()
                    if (gitActionTurn.getAndSet(false)) changes.gitActionCompleted()
                    changes.refresh(statsOnly = true)
                }
        }
    }

    companion object {
        const val PUT_BACK_TRIES = 3
        val PUT_BACK_RETRY = 1.seconds

        /** Enough for a screenful and some scrollback. Older messages are not paged in yet. */
        const val MESSAGE_LIMIT = 100

        /** A plan is read back through at most 1,000 messages older than the loaded ones. */
        const val OLDER_PLAN_PAGE = 100
        const val OLDER_PLAN_PAGES = 10

        /** A long session the daemon has not opened yet can take up to a minute to load. */
        val LOAD_TIMEOUT = 60.seconds

        /** The daemon summarizes the history with a model call; 10 messages took 124 s on droid 0.244.0. */
        val COMPACT_TIMEOUT = 10.minutes
        const val TURN_START_TIMEOUT_MS = 10_000L
        const val GIT_ACTION_NOT_STARTED = "The git action was recorded but did not start:"
        const val FAILED_TO_RENAME = "Failed to rename session"
        const val FAILED_TO_ARCHIVE = "Failed to archive session"

        /** Desktop's fork title for a session with none. */
        const val UNTITLED = "Untitled"

        /** Desktop's starting title for a fork of a session titled [title]. */
        fun forkTitle(title: String?) = "[Fork] ${title?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in PLACEHOLDER_TITLES } ?: UNTITLED}"
    }
}

/** What a load learned about its mission settings: whether it dropped them, and the last echo before its answer. */
private class LoadOutcome(val dropped: Boolean, val echoed: MissionSettings?)

private suspend fun <T> optionalCall(what: String, debug: DebugLog, block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    debug.record(Category.Sessions, "$what failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
    null
}

private suspend fun listModels(connection: DaemonConnection, debug: DebugLog): List<ModelInfo>? =
    optionalCall("list_models", debug) { connection.call(DaemonMethods.ListModels, ListModelsParams()).models.filterNot { it.disabled } }

internal fun describe(e: Exception): String = when (e) {
    is DaemonError -> e.message ?: "The daemon returned error ${e.code}."
    is ConnectionLostException -> "The connection was lost. Check your connection and try again."
    is NotConnectedException -> "The machine is not connected."
    is CallTimeoutException -> "The machine did not respond in time."
    is IOException -> if (e.javaClass == IOException::class.java) e.message ?: "Check your connection." else "Check your connection."
    else -> e.message ?: e.javaClass.simpleName
}

/** A session `/fork` or the session menu's Fork made, with its chosen title. */
data class Forked(val sessionId: String, val title: String)

sealed interface Rewind {
    data object Idle : Rewind

    data object Running : Rewind

    data class Failed(val message: String) : Rewind
}

/** A session a rewind made, and the text of the message it was rewound to. */
data class Rewound(val sessionId: String, val text: String)

private const val REWIND_PREVIEW_LENGTH = 160

/** Desktop's preview of the message a rewind goes back to: whitespace collapsed, cut at 160 characters. */
internal fun rewindPreview(text: String): String {
    val collapsed = text.replace(Regex("\\s+"), " ").trim()
    if (collapsed.length <= REWIND_PREVIEW_LENGTH) return collapsed
    // Cutting between a surrogate pair would leave half an emoji.
    val end = if (collapsed[REWIND_PREVIEW_LENGTH - 1].isHighSurrogate()) REWIND_PREVIEW_LENGTH - 1 else REWIND_PREVIEW_LENGTH
    return collapsed.take(end) + "\u2026"
}

/** Identity of an unanswered send attempt, carried by its restored draft so an explicit resend dedups. */
data class RetryAttempt(val messageId: String, val fingerprint: String)

/** A draft returned to the composer, carrying its attachments and optional uncertain attempt identity. */
data class RestoredDraft(
    val text: String,
    val attachments: List<Attachment> = emptyList(),
    val skipped: Skipped? = null,
    val retry: RetryAttempt? = null,
)

/** How the daemon answered a send. */
internal sealed interface SendOutcome {
    data object Delivered : SendOutcome

    data class Refused(val reason: String) : SendOutcome

    /** No answer came, so the daemon may have the message. */
    data class Unanswered(
        val reason: String,
        val retry: RetryAttempt,
        val pending: UnansweredSlot.Pending?,
    ) : SendOutcome

    /** Stopped by sign-out or account switch before the RPC went out. */
    data object Cancelled : SendOutcome
}

internal enum class DeliverGate { Proceed, Cancelled, SaveFailed }

enum class RetryStart { Started, SaveFailed, NotReady }

/**
 * Each machine's `legacyModelOverrides` from `daemon.get_default_settings`, the legacy models the
 * user chose to keep. The daemon holds one list per machine, so its chats and New session share it.
 */
class LegacyOverrides(private val scope: CoroutineScope, private val debug: DebugLog = DebugLog.None) {
    data class Read(val ids: List<String>, val since: Long)

    data class Keep(val at: Long, val machineId: String, val modelId: String, val acknowledgedAt: Long? = null)

    /**
     * Every mark comes from one clock, so a read sent after a keep was acknowledged lists it, and
     * whatever was marked before [clearedAt] belongs to a user who signed out.
     */
    data class State(val reads: Map<String, Read> = emptyMap(), val keeps: List<Keep> = emptyList(), val clearedAt: Long = 0) {
        private val byMachine: Map<String, List<String>> = (reads.keys + keeps.map { it.machineId }).associateWith { machineId ->
            val read = reads[machineId]
            val unseen = keeps.filter { it.machineId == machineId && (it.acknowledgedAt ?: Long.MAX_VALUE) > (read?.since ?: 0) }
            (read?.ids.orEmpty() + unseen.map { it.modelId }).distinct()
        }

        operator fun get(machineId: String): List<String> = byMachine[machineId].orEmpty()

        fun read(machineId: String, ids: List<String>, since: Long): State =
            if (since < clearedAt || since < (reads[machineId]?.since ?: 0)) this else copy(reads = reads + (machineId to Read(ids, since)))

        fun kept(at: Long, machineId: String, modelId: String): State =
            if (at < clearedAt || modelId in get(machineId)) this else copy(keeps = keeps + Keep(at, machineId, modelId))

        /** A refusal drops only the keep, so a model the daemon lists stays kept. */
        fun answered(at: Long, acknowledgedAt: Long?): State = copy(
            keeps = if (acknowledgedAt == null) keeps.filterNot { it.at == at } else keeps.map { if (it.at == at) it.copy(acknowledgedAt = acknowledgedAt) else it },
        )
    }

    private val state = MutableStateFlow(State())
    val byMachine: StateFlow<State> = state.asStateFlow()

    private val clock = AtomicLong()

    /** The point to pass to [loaded] for a defaults request sent now. */
    fun mark(): Long = clock.incrementAndGet()

    fun loaded(machineId: String, ids: List<String>, since: Long) = state.update { it.read(machineId, ids, since) }

    suspend fun load(machineId: String, connection: DaemonConnection) {
        val since = mark()
        val settings = optionalCall("get_default_settings", debug) { connection.call(DaemonMethods.GetDefaultSettings, NoParams) } ?: return
        loaded(machineId, settings.legacyModelOverrides, since)
    }

    fun keep(machineId: String, connection: DaemonConnection, modelId: String) {
        val at = mark()
        if (state.updateAndGet { it.kept(at, machineId, modelId) }.keeps.none { it.at == at }) return
        scope.launch {
            val acknowledged = optionalCall("update_session_defaults", debug) {
                connection.call(DaemonMethods.UpdateSessionDefaults, UpdateSessionDefaultsParams(acknowledgeLegacyModelId = modelId))
            }
            val answeredAt = mark()
            state.update { it.answered(at, answeredAt.takeIf { acknowledged != null }) }
        }
    }

    fun clear() {
        state.value = State(clearedAt = mark())
    }
}

/** SHA-256 fingerprint of what a send carries, so retries match without retaining base64 payloads. */
private fun sendFingerprint(text: String, images: List<ImageSource>, files: List<FileSource>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun put(value: String) {
        val bytes = value.toByteArray()
        digest.update(
            byteArrayOf(
                (bytes.size ushr 24).toByte(),
                (bytes.size ushr 16).toByte(),
                (bytes.size ushr 8).toByte(),
                bytes.size.toByte(),
            ),
        )
        digest.update(bytes)
    }
    put(text)
    put("img:${images.size}")
    images.forEach {
        put(it.type)
        put(it.mediaType)
        put(it.data)
    }
    put("file:${files.size}")
    files.forEach { file ->
        when (file) {
            is FileSource.Pdf -> {
                put("pdf")
                put(if (file.name == null) "0" else "1:${file.name}")
                put(file.mediaType)
                put(file.data)
            }
            is FileSource.Text -> {
                put("text")
                put(if (file.name == null) "0" else "1:${file.name}")
                put(file.mediaType)
                put(file.data)
            }
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal class UnansweredSlot {
    sealed interface Claim {
        val reusedMessageId: String?
        fun recordUnanswered(messageId: String): Pending?
    }

    sealed interface Pending {
        fun isCurrent(): Boolean
        fun clearIfCurrent(): Boolean
    }

    private sealed interface State
    private class ClaimToken : State

    private class ClaimHandle(
        private val slot: AtomicReference<State?>,
        private val token: ClaimToken,
        private val fingerprint: String,
        override val reusedMessageId: String?,
    ) : Claim {
        override fun recordUnanswered(messageId: String): Pending? {
            val next = PendingEntry(slot, fingerprint, messageId)
            return if (slot.compareAndSet(token, next)) next else null
        }
    }

    private class PendingEntry(
        private val slot: AtomicReference<State?>,
        val fingerprint: String,
        val messageId: String,
    ) : State, Pending {
        override fun isCurrent(): Boolean = slot.get() === this
        override fun clearIfCurrent(): Boolean = slot.compareAndSet(this, null)
    }

    private val state = AtomicReference<State?>(null)

    fun claim(fingerprint: String): Claim {
        val token = ClaimToken()
        val previous = state.getAndSet(token)
        val earlier = (previous as? PendingEntry)?.takeIf { it.fingerprint == fingerprint }?.messageId
        return ClaimHandle(state, token, fingerprint, earlier)
    }

    fun endRetry() {
        state.set(null)
    }

    fun clearIfPending(messageId: String) {
        val current = state.get() as? PendingEntry ?: return
        if (current.messageId == messageId) state.compareAndSet(current, null)
    }
}

/**
 * A session the daemon made for a spec approved in a new chat. [firstMessage] is the prompt the
 * phone sends to start it, or null when another client asked for it and starts it.
 */
data class SpecHandoff(val sessionId: String, val firstMessage: String?)

/**
 * The spec handoffs this phone asked for, by machine and old session, until the daemon names the new
 * session. [start] gets each one as it lands, and [created] tells the old chat, if it is still open.
 */
class SpecHandoffs(private val lock: Any = Any(), private val start: (machineId: String, SpecHandoff) -> Unit = { _, _ -> }) {
    private val _pending = MutableStateFlow<Map<Pair<String, String>, String>>(emptyMap())

    /** The `specHandoffId` sent, by machine and old session. */
    val pending: StateFlow<Map<Pair<String, String>, String>> = _pending.asStateFlow()

    private val _created = MutableSharedFlow<Pair<Pair<String, String>, SpecHandoff>>(extraBufferCapacity = 64)

    /** Each handoff, with the machine and old session it came from. */
    val created: SharedFlow<Pair<Pair<String, String>, SpecHandoff>> = _created.asSharedFlow()

    /** A fresh `specHandoffId` for an answer from [sessionId] that asks for a new session. */
    fun ask(machineId: String, sessionId: String): String =
        UUID.randomUUID().toString().also { id -> _pending.update { it + ((machineId to sessionId) to id) } }

    fun clear() = _pending.update { emptyMap() }

    fun forget(machineId: String, sessionId: String, handoffId: String) =
        _pending.update { if (it[machineId to sessionId] == handoffId) it - (machineId to sessionId) else it }

    /** [sessionId]'s turn ended, and the daemon names the new session before that, so no handoff is coming, as desktop decides. */
    fun ended(machineId: String, sessionId: String) = _pending.update { it - (machineId to sessionId) }

    /**
     * The daemon made the new session. Desktop starts it only when the id is the one it sent, and
     * otherwise just opens it; a handoff this phone did not ask for is left to the client that did.
     * The old chat and [ChatSessions] both report the notification, and only the first report counts.
     * Taking the handoff and starting it hold [lock], so a [clear] under it finds either no handoff or its started chat.
     */
    fun report(machineId: String, event: SessionEvent.SpecHandoffSessionCreated) {
        val from = machineId to event.sessionId
        val handoff = synchronized(lock) {
            val asked = _pending.getAndUpdate { it - from }[from] ?: return
            SpecHandoff(event.newSessionId, event.initialPrompt.takeIf { event.specHandoffId == asked }).also { start(machineId, it) }
        }
        _created.tryEmit(from to handoff)
    }
}

/** What a new session on a machine starts with, and the models it can pick from. */
data class SessionDefaults(val settings: SessionSettings, val models: List<ModelInfo>)

/**
 * Every open [ChatController], by machine and session, plus New session's first messages. Owned by the app so an Activity
 * recreated by rotation finds its controller again, and so a first message outlives the screen that sent it.
 */
class ChatSessions(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<String, DaemonConnection>>,
    private val credentials: CredentialSource,
    private val broker: ApprovalsBroker,
    private val debug: DebugLog = DebugLog.None,
    private val onTurnStarted: () -> Unit = {},
    private val onLeftWorking: (machineId: String, sessionId: String) -> Unit = { _, _ -> },
    private val onRenamed: (machineId: String, sessionId: String, title: String) -> Unit = { _, _, _ -> },
    private val onArchived: (machineId: String, sessionId: String, archivedAt: String) -> Unit = { _, _, _ -> },
    private val onForked: (machineId: String, sessionId: String, title: String, cwd: String?) -> Unit = { _, _, _, _ -> },
    private val firstTurns: FirstTurnStorage = FirstTurnStorage.Memory(),
    /** How long a first message waits for its new session to load before it goes to that session's composer instead. */
    private val firstTurnWait: Duration = FIRST_TURN_WAIT,
    private val reconcileRetry: Duration = RECONCILE_RETRY,
    initialAccount: String? = null,
    private val accountScoped: Boolean = initialAccount != null,
    private val loadTimeout: Duration = ChatController.LOAD_TIMEOUT,
    private val replacementLookupTimeout: Duration = REPLACEMENT_LOOKUP_TIMEOUT,
) {
    private val open = mutableMapOf<Pair<String, String>, ChatController>()

    /** Chats a screen opened and has not closed since, by task id. */
    private val shown = mutableMapOf<Pair<String, String>, MutableSet<Int>>()

    /** How many app sends hold each chat open, so a screen that closes it meanwhile cannot cancel them. */
    private val holds = mutableMapOf<Pair<String, String>, Int>()

    /** Moves on at each sign-out or account suspension, under the same lock that drops the chats, so work begun before it changes nothing after. */
    private var epoch = 0

    /** The parent of every first message's work, which sign-out cancels. */
    private var work = SupervisorJob(scope.coroutineContext[Job])

    private var currentAccount: String? = initialAccount
    private var signedIn: Boolean = !accountScoped || initialAccount != null
    private var allTurns: List<FirstTurn> = firstTurns.load().map { it.afterRestart() }
    private val reconciling = mutableMapOf<String, Job>()
    private val retryAttachments = mutableMapOf<String, List<Attachment>>()
    private val refusedDrafts = mutableMapOf<Pair<String, String>, MutableList<RestoredDraft>>()
    private val unanswered = mutableMapOf<Pair<String, String>, UnansweredSlot>()
    private var flushJob: Job? = null

    private val _turns = MutableStateFlow<List<FirstTurn>>(emptyList())

    /** Every first message New session sent that the daemon has not been seen to take, oldest first. */
    val turns: StateFlow<List<FirstTurn>> = _turns.asStateFlow()

    private val _created = MutableStateFlow<SessionKey?>(null)

    /** The session a start just made, until [acknowledge], for the app to open. */
    val created: StateFlow<SessionKey?> = _created.asStateFlow()

    private val _defaults = MutableStateFlow<Map<String, SessionDefaults>>(emptyMap())

    /** By machine, from [loadDefaults]. */
    val defaults: StateFlow<Map<String, SessionDefaults>> = _defaults.asStateFlow()

    val legacy = LegacyOverrides(scope, debug)

    /** Opened by [openInBackground] and not by the screen since, so [release] may close them. */
    private val background = mutableSetOf<Pair<String, String>>()

    // The app sends the first message, so it still goes when the old chat was left before the daemon answered.
    private val handoffs = SpecHandoffs(lock = open) { machineId, handoff ->
        handoff.firstMessage?.let { sendHandoffMessage(machineId, handoff.sessionId, it) }
    }

    private val listening = mutableMapOf<DaemonConnection, Job>()

    init {
        scope.launch {
            connections.collect {
                // Signing out drops every connection, and the next user's machines may have other defaults.
                if (it.isEmpty()) {
                    _defaults.value = emptyMap()
                    legacy.clear()
                }
                listenForHandoffs(it)
            }
        }
        synchronized(open) {
            if (signedIn) {
                applyAccountLocked(currentAccount)
                reconcileUnknownLocked(epoch)
            } else {
                if (allTurns.isNotEmpty() && !firstTurns.save(allTurns)) {
                    debug.record(Category.Sessions, "first turns restart save failed")
                }
                _turns.value = emptyList()
            }
        }
    }

    /** Called only from the one collector of [connections]. A connection that stays keeps its listener. */
    private fun listenForHandoffs(byMachine: Map<String, DaemonConnection>) {
        val machineOf = byMachine.entries.associate { (machineId, connection) -> connection to machineId }
        (listening.keys - machineOf.keys).forEach { listening.remove(it)?.cancel() }
        for ((connection, machineId) in machineOf) {
            listening.getOrPut(connection) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    connection.events.collect {
                        if (it is SessionEvent.SpecHandoffSessionCreated) handoffs.report(machineId, it)
                        if (it is SessionEvent.AgentTurnCompleted) handoffs.ended(machineId, it.sessionId)
                    }
                }
            }
        }
    }

    /**
     * Observes [authState] and [explicitSignOuts]. Credential expiry closes open chats and pauses work while keeping the
     * account's drafts on disk for same-user re-sign-in. Explicit sign-out or signing in as a different account clears them.
     */
    suspend fun observeAuth(authState: Flow<AuthState>, explicitSignOuts: Flow<Unit>) = coroutineScope {
        launch {
            explicitSignOuts.collect { signOutCleanup() }
        }
        launch {
            authState.collect { state ->
                when (state) {
                    is AuthState.SignedIn -> onSignedIn(state.credential.accountId())
                    else -> suspendAccount()
                }
            }
        }
    }

    /**
     * Closes every chat each time [signedIn] is false, held and handed-off ones no screen shows included, and drops the
     * handoffs and first messages still on their way, so none loads again with the next account's credential.
     */
    suspend fun clearWhenSignedOut(signedIn: Flow<Boolean>) {
        signedIn.collect { now ->
            if (!now) signOutCleanup()
        }
    }

    /**
     * Erases persisted first turns and closes the send gate inside one locked cleanup before explicit sign-out.
     * Returns false without modifying state or arming any deferred purge when the disk commit fails.
     */
    fun clearTurnsForSignOut(): Boolean {
        val chats = synchronized(open) {
            // Memory can be empty while disk still holds a record whose removal failed to commit.
            if (!firstTurns.save(emptyList())) {
                debug.record(Category.Sessions, "first turns sign-out commit failed")
                return false
            }
            allTurns = emptyList()
            _turns.value = emptyList()
            currentAccount = null
            signedIn = false
            resetSessionStateLocked()
        }
        chats.forEach(ChatController::close)
        return true
    }

    private fun signOutCleanup(): Boolean {
        var cleaned = true
        // One block with the epoch, so a start that answers meanwhile cannot hold a chat this has already dropped.
        val chats = synchronized(open) {
            currentAccount = null
            signedIn = false
            if (firstTurns.save(emptyList())) {
                allTurns = emptyList()
                _turns.value = emptyList()
            } else {
                cleaned = false
                debug.record(Category.Sessions, "first turns sign-out cleanup failed")
            }
            resetSessionStateLocked()
        }
        chats.forEach(ChatController::close)
        return cleaned
    }

    private fun suspendAccount() {
        val chats = synchronized(open) {
            val chatsToClose = resetSessionStateLocked()
            signedIn = false
            _turns.value = emptyList()
            val paused = allTurns.map { it.afterRestart() }
            if (paused != allTurns) {
                allTurns = paused
                if (!firstTurns.save(paused)) {
                    debug.record(Category.Sessions, "first turns suspend save failed")
                    scheduleFlushLocked(epoch)
                }
            }
            chatsToClose
        }
        chats.forEach(ChatController::close)
    }

    private fun onSignedIn(accountId: String) {
        val chats = synchronized(open) {
            val switching = currentAccount != null && currentAccount != accountId
            val chatsToClose = if (switching) resetSessionStateLocked() else emptyList()
            currentAccount = accountId
            signedIn = true
            applyAccountLocked(accountId)
            reconcileUnknownLocked(epoch)
            chatsToClose
        }
        chats.forEach(ChatController::close)
    }

    /** Called under [open]. Advances the epoch, cancels in-flight work, and clears open chats and holds. */
    private fun resetSessionStateLocked(): List<ChatController> {
        epoch++
        work.cancel()
        work = SupervisorJob(scope.coroutineContext[Job])
        flushJob?.cancel()
        flushJob = null
        reconciling.clear()
        retryAttachments.clear()
        refusedDrafts.clear()
        unanswered.clear()
        handoffs.clear()
        background.clear()
        shown.clear()
        holds.clear()
        _created.value = null
        return open.values.toList().also { open.clear() }
    }

    /** Called under [open]. Scopes persisted turns to [accountId], dropping only foreign accounts' records. */
    private fun applyAccountLocked(accountId: String?) {
        val normalized = if (accountId == null) {
            allTurns
        } else {
            allTurns.mapNotNull { turn ->
                when (turn.accountId) {
                    null -> turn.copy(accountId = accountId)
                    accountId -> turn
                    else -> null
                }
            }
        }
        val changed = normalized != allTurns
        allTurns = normalized
        if (changed || normalized.any { it.phase is FirstTurnPhase.Unknown }) {
            if (!firstTurns.save(normalized)) {
                debug.record(Category.Sessions, "first turns account sync save failed")
                scheduleFlushLocked(epoch)
            }
        }
        _turns.value = visibleTurnsLocked()
    }

    /** Called under [open]. Starts reconciliation for every Unknown turn not already being checked. */
    private fun reconcileUnknownLocked(mine: Int) {
        _turns.value.forEach { turn ->
            val unknown = turn.phase as? FirstTurnPhase.Unknown ?: return@forEach
            if (unknown.error == null) startReconcileLocked(turn, unknown, mine)
        }
    }

    /** Called under [open]. Starts reconciliation for [turn] if not already running. */
    private fun startReconcileLocked(turn: FirstTurn, unknown: FirstTurnPhase.Unknown, mine: Int) {
        if (turn.attempt in reconciling) return
        reconcile(turn, unknown, mine)?.let { reconciling[turn.attempt] = it }
    }

    /** Retries delivery verification for a timed-out live start against its existing session id without creating a new one. */
    fun retryUnknown(attempt: String): Boolean = synchronized(open) {
        if (!signedIn) return false
        val turn = allTurns.firstOrNull { it.attempt == attempt } ?: return false
        val unknown = turn.phase as? FirstTurnPhase.Unknown ?: return false
        if (unknown.error == null) return false
        val cleared = unknown.copy(error = null)
        val mine = epoch
        settleTurnLocked(attempt, mine) { cleared }
        startReconcileLocked(turn.copy(phase = cleared), cleared, mine)
        true
    }

    fun keepLegacy(machineId: String, model: ModelInfo) {
        connections.value[machineId]?.let { legacy.keep(machineId, it, model.id) }
    }

    /**
     * `daemon.get_default_settings` and `daemon.list_models`, fetched again on every call since they
     * can change between sheet opens. The cached ones stay in [defaults] until the answer replaces them.
     */
    fun loadDefaults(machineId: String) {
        val connection = connections.value[machineId] ?: return
        scope.launch {
            val since = legacy.mark()
            val settings = optionalCall("get_default_settings", debug) { connection.call(DaemonMethods.GetDefaultSettings, NoParams) } ?: return@launch
            legacy.loaded(machineId, settings.legacyModelOverrides, since)
            val modelId = settings.modelId ?: return@launch
            val models = listModels(connection, debug) ?: return@launch
            val start = SessionSettings(
                modelId = modelId,
                reasoningEffort = settings.reasoningEffort ?: models.firstOrNull { it.id == modelId }?.defaultReasoningEffort.orEmpty(),
                interactionMode = settings.interactionMode,
                autonomyLevel = settings.autonomyLevel,
                availableAutonomyLevels = settings.availableAutonomyLevels,
            )
            _defaults.update { it + (machineId to SessionDefaults(start, models)) }
        }
    }

    fun open(machineId: String, sessionId: String, taskId: Int = 0): ChatController {
        val key = machineId to sessionId
        val task = taskId.coerceAtLeast(0)
        val (chat, held, refused) = synchronized(open) {
            background -= key
            shown.getOrPut(key) { mutableSetOf() } += task
            val created = controller(machineId, sessionId)
            val waiting = allTurns.waitingIn(machineId, sessionId)
            Triple(created, waiting?.let { retryAttachments.remove(it.attempt) }, refusedDrafts.remove(key))
        }
        held?.let(chat::restoreAttachments)
        refused?.asReversed()?.forEach { restoreDraft(chat, it) }
        return chat
    }

    fun close(machineId: String, sessionId: String, taskId: Int = 0) {
        val key = machineId to sessionId
        val task = taskId.coerceAtLeast(0)
        var releaseOn: ChatController? = null
        val toClose = synchronized(open) {
            background -= key
            val tasks = shown[key]
            tasks?.remove(task)
            if (tasks != null && tasks.isEmpty()) shown.remove(key)
            val stillShown = key in shown
            if (stillShown || key in holds) {
                releaseOn = open[key]
                null
            } else {
                open.remove(key)
            }
        }
        releaseOn?.releaseFiles(task)
        toClose?.let { closed(machineId, sessionId, it) }
    }

    /** Closes every session entry owned by [taskId] and releases its per-task FilesControllers. */
    fun closeTask(taskId: Int) = dropTasks { it == taskId.coerceAtLeast(0) }

    /** Drops every task not in [liveTaskIds] from [shown] and releases its per-task FilesControllers. */
    fun retainTasks(liveTaskIds: Set<Int>) = dropTasks { it !in liveTaskIds }

    private fun dropTasks(drop: (Int) -> Boolean) {
        val toRelease = mutableListOf<Pair<ChatController, Int>>()
        val toClose = mutableListOf<Triple<String, String, ChatController>>()
        synchronized(open) {
            val iter = shown.entries.iterator()
            while (iter.hasNext()) {
                val (key, tasks) = iter.next()
                val removed = tasks.filter(drop)
                if (removed.isEmpty()) continue
                tasks.removeAll(removed)
                if (tasks.isEmpty()) iter.remove()
                val chat = open[key] ?: continue
                if (key !in shown && key !in holds && key !in background) {
                    open.remove(key)
                    toClose += Triple(key.first, key.second, chat)
                }
            }
            for (chat in open.values) {
                for (task in chat.fileTaskIds()) {
                    if (drop(task)) toRelease += chat to task
                }
            }
        }
        for ((chat, task) in toRelease) chat.releaseFiles(task)
        for ((machineId, sessionId, chat) in toClose) closed(machineId, sessionId, chat)
    }

    private fun closed(machineId: String, sessionId: String, chat: ChatController) {
        if (chat.state.value.working) onLeftWorking(machineId, sessionId)
        chat.close()
    }

    /** Called under the lock. Keeps the chat open until [unhold], whatever its screen does meanwhile. */
    private fun hold(key: Pair<String, String>): ChatController {
        holds[key] = (holds[key] ?: 0) + 1
        return controller(key.first, key.second)
    }

    /** Ends a [hold] taken in [mine], closing the chat when [close] and nothing else keeps it. */
    private fun unhold(key: Pair<String, String>, mine: Int, close: Boolean = true) {
        val chat = synchronized(open) {
            if (epoch != mine) return
            val left = (holds[key] ?: return) - 1
            if (left > 0) {
                holds[key] = left
                null
            } else {
                holds -= key
                if (close && key !in shown && key !in background) open.remove(key) else null
            }
        }
        chat?.let { closed(key.first, key.second, it) }
    }

    // A refused handoff message waits in the chat's channel for its screen, so that chat stays open.
    private fun sendHandoffMessage(machineId: String, sessionId: String, text: String) {
        val key = machineId to sessionId
        val (chat, mine) = synchronized(open) { hold(key) to epoch }
        chat.sendWhenReady(text) { delivered -> unhold(key, mine, close = delivered) }
    }

    /** Closes the chat a rewind came [from] and opens the session it made with the message in its composer. */
    fun rewound(machineId: String, from: String, rewound: Rewound, taskId: Int = 0) {
        close(machineId, from, taskId)
        open(machineId, rewound.sessionId, taskId).prefill(rewound.text)
    }

    /** A chat the screen does not show, loaded so the daemon re-sends the session's pending request. */
    fun openInBackground(machineId: String, sessionId: String): ChatController = synchronized(open) {
        if (machineId to sessionId !in open) background += machineId to sessionId
        controller(machineId, sessionId)
    }

    /** Closes a chat [openInBackground] opened, unless the screen opened it since or an app send holds it. */
    fun release(machineId: String, sessionId: String) = synchronized(open) {
        val key = machineId to sessionId
        if (background.remove(key) && key !in holds) open.remove(key) else null
    }?.close()

    private fun controller(machineId: String, sessionId: String) =
        open.getOrPut(machineId to sessionId) {
            ChatController(
                machineId,
                sessionId,
                connections,
                credentials,
                broker,
                scope,
                debug,
                legacy = legacy,
                onTurnStarted = onTurnStarted,
                specHandoffs = handoffs,
                onRenamed = { onRenamed(machineId, sessionId, it) },
                onArchived = { onArchived(machineId, sessionId, it) },
                onForked = { id, title, cwd -> onForked(machineId, id, title, cwd) },
                firstTurns = _turns,
                onRetryFirstTurn = { attempt, text, attachments -> retryFirstTurn(machineId, sessionId, attempt, text, attachments) },
                onDiscardFirstTurn = ::discardTurn,
                onSendReplacement = { text, attachments, skipped, retry -> sendReplacement(machineId, sessionId, text, attachments, skipped, retry) },
                unanswered = unanswered.getOrPut(machineId to sessionId) { UnansweredSlot() },
                loadTimeout = loadTimeout,
            )
        }

    /**
     * Starts a session on [machineId] in [cwd] with [settings], if picked, whose first turn is [firstMessage]. The message is
     * committed to storage before any RPC starts; returns false when the disk write fails. Retires only [retiringAttempt]
     * if it was a Failed attempt, leaving all unseen failures intact. A [retiringAttempt] that no longer names a Failed record
     * was already retried or discarded, so nothing starts and the call returns true.
     */
    fun create(
        machineId: String,
        cwd: String,
        settings: SessionSettings? = null,
        firstMessage: String,
        retiringAttempt: String? = null,
    ): Boolean = synchronized(open) {
        if (retiringAttempt != null && allTurns.none { it.attempt == retiringAttempt && it.phase is FirstTurnPhase.Failed }) {
            return@synchronized true
        }
        val folder = cwd.trim()
        val sessionId = UUID.randomUUID().toString()
        val phase = if (folder.isEmpty()) FirstTurnPhase.Failed("Choose a folder for the session.") else FirstTurnPhase.Creating(sessionId)
        val turn = FirstTurn(UUID.randomUUID().toString(), firstMessage, machineId, folder, settings, phase, accountId = currentAccount)
        val next = allTurns.filterNot { it.attempt == retiringAttempt } + turn
        if (!persistStrictLocked(next)) return@synchronized false
        val mine = epoch
        if (phase is FirstTurnPhase.Creating) launchWork(mine) { start(turn, sessionId, mine) }
        true
    }

    /** Explicitly discards a single saved first turn by [attempt] id. Returns false when disk commit fails. */
    fun discardTurn(attempt: String): Boolean = synchronized(open) {
        val next = allTurns.filterNot { it.attempt == attempt }
        if (next.size == allTurns.size) return@synchronized true
        if (!persistStrictLocked(next)) return@synchronized false
        reconciling.remove(attempt)?.cancel()
        retryAttachments.remove(attempt)
        true
    }

    fun acknowledge(session: SessionKey) {
        _created.compareAndSet(session, null)
    }

    /** Runs [block] as first-message work of [mine], unless a sign-out has come since. */
    private fun launchWork(mine: Int, block: suspend CoroutineScope.() -> Unit): Job? =
        synchronized(open) { if (epoch == mine) scope.launch(work, block = block) else null }

    /** Pairs an already-acquired [hold] on [key] with [block]'s completion, even if cancelled before starting. */
    private fun holdUntilDone(key: Pair<String, String>, mine: Int, block: suspend CoroutineScope.() -> Unit) {
        val job = launchWork(mine, block)
        if (job == null) unhold(key, mine) else job.invokeOnCompletion { unhold(key, mine) }
    }

    private fun retryFirstTurn(
        machineId: String,
        sessionId: String,
        attempt: String,
        text: String,
        attachments: List<Attachment>,
    ): RetryStart {
        val key = machineId to sessionId
        val (chat, mine, updated, previous) = synchronized(open) {
            val existing = allTurns.firstOrNull {
                it.attempt == attempt && it.machineId == machineId && (it.phase as? FirstTurnPhase.Refused)?.sessionId == sessionId
            } ?: return RetryStart.NotReady
            val delivering = existing.copy(text = text, phase = FirstTurnPhase.Delivering(sessionId))
            val next = allTurns.map { if (it.attempt == attempt) delivering else it }
            if (!persistStrictLocked(next)) return RetryStart.SaveFailed
            if (attachments.isNotEmpty()) retryAttachments[attempt] = attachments
            RetryContext(hold(key), epoch, delivering, existing)
        }
        var handedOff = false
        try {
            val deferred = chat.postDurable(
                text,
                attachments,
                messageId = attempt,
                beforeSend = { synchronized(open) { epoch == mine && allTurns.any { it.attempt == attempt } } },
            )
            if (deferred == null) {
                synchronized(open) {
                    if (epoch == mine) {
                        retryAttachments.remove(attempt)
                        val rolledBack = allTurns.map { if (it.attempt == attempt) previous else it }
                        settleLocked(rolledBack, mine)
                    }
                }
                return RetryStart.NotReady
            }
            handedOff = true
            holdUntilDone(key, mine) {
                val outcome = deferred.await()
                finishDelivery(updated, sessionId, outcome, mine)
            }
            return RetryStart.Started
        } finally {
            if (!handedOff) unhold(key, mine)
        }
    }

    private suspend fun start(turn: FirstTurn, asked: String, mine: Int) {
        val connection = connections.value[turn.machineId]
        if (connection == null) {
            settleTurn(turn.attempt, mine) { FirstTurnPhase.Failed("The machine is not connected.") }
            return
        }
        val credential = try {
            credentials.freshCredential(forceRefresh = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debug.record(Category.Sessions, "initialize_session failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            settleTurn(turn.attempt, mine) { FirstTurnPhase.Failed(describe(e)) }
            return
        }
        if (credential == null) {
            settleTurn(turn.attempt, mine) { FirstTurnPhase.Failed("You are signed out.") }
            return
        }
        val made = try {
            initialize(connection, credential.bearer, turn.cwd, turn.settings, asked)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DaemonError) {
            debug.record(Category.Sessions, "initialize_session failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            settleTurn(turn.attempt, mine) { FirstTurnPhase.Failed(if (isMissingFolder(e)) missingFolderMessage(turn.cwd) else describe(e)) }
            return
        } catch (e: NotConnectedException) {
            debug.record(Category.Sessions, "initialize_session failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            settleTurn(turn.attempt, mine) { FirstTurnPhase.Failed(describe(e)) }
            return
        } catch (e: Exception) {
            debug.record(Category.Sessions, "initialize_session failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            val unknown = FirstTurnPhase.Unknown(asked, created = false, resume = true)
            synchronized(open) {
                if (epoch != mine || allTurns.none { it.attempt == turn.attempt }) return
                settleTurnLocked(turn.attempt, mine) { unknown }
                startReconcileLocked(turn.copy(phase = unknown), unknown, mine)
            }
            return
        }
        openAndHold(turn, made, mine)?.let { deliverHeld(turn, made, it, mine) }
    }

    private fun openAndHold(
        turn: FirstTurn,
        sessionId: String,
        mine: Int,
        stillEligible: (FirstTurn) -> Boolean = { true },
        releaseReconciling: Boolean = false,
    ): ChatController? = synchronized(open) {
        if (epoch != mine || allTurns.none { it.attempt == turn.attempt && stillEligible(it) }) return null
        settleTurnLocked(turn.attempt, mine) { FirstTurnPhase.Created(sessionId) }
        if (releaseReconciling) reconciling.remove(turn.attempt)
        _created.value = SessionKey(turn.machineId, sessionId)
        hold(turn.machineId to sessionId)
    }

    private suspend fun deliverHeld(turn: FirstTurn, sessionId: String, chat: ChatController, mine: Int) {
        val key = turn.machineId to sessionId
        try {
            val outcome = chat.deliverFirst(
                text = turn.text,
                messageId = turn.attempt,
                wait = firstTurnWait,
                onSending = {
                    synchronized(open) {
                        if (epoch != mine || allTurns.none { it.attempt == turn.attempt }) return@deliverFirst DeliverGate.Cancelled
                        if (updateTurnStrictLocked(turn.attempt) { FirstTurnPhase.Delivering(sessionId) }) DeliverGate.Proceed else DeliverGate.SaveFailed
                    }
                },
                beforeSend = { synchronized(open) { epoch == mine && allTurns.any { it.attempt == turn.attempt } } },
            )
            finishDelivery(turn, sessionId, outcome, mine)
        } finally {
            unhold(key, mine)
        }
    }

    private fun finishDelivery(turn: FirstTurn, sessionId: String, outcome: SendOutcome, mine: Int) {
        when (outcome) {
            SendOutcome.Delivered -> synchronized(open) {
                if (epoch != mine) return
                retryAttachments.remove(turn.attempt)
                settleTurnLocked(turn.attempt, mine) { null }
            }
            is SendOutcome.Refused -> synchronized(open) {
                if (epoch != mine) return
                settleTurnLocked(turn.attempt, mine) { FirstTurnPhase.Refused(sessionId, outcome.reason) }
                giveBackAttachmentsLocked(turn.attempt, turn.machineId to sessionId)
            }
            is SendOutcome.Unanswered -> {
                val unknown = FirstTurnPhase.Unknown(sessionId, created = true)
                synchronized(open) {
                    if (epoch != mine) return
                    settleTurnLocked(turn.attempt, mine) { unknown }
                    startReconcileLocked(turn.copy(phase = unknown), unknown, mine)
                }
            }
            SendOutcome.Cancelled -> Unit
        }
    }

    private fun sendReplacement(
        machineId: String,
        sessionId: String,
        text: String,
        attachments: List<Attachment>,
        skipped: Skipped?,
        retry: RetryAttempt? = null,
    ): Boolean {
        val key = machineId to sessionId
        val (chat, mine) = synchronized(open) {
            if (!signedIn) return false
            hold(key) to epoch
        }
        var handedOff = false
        try {
            val deferred = chat.postOrdinary(
                text,
                attachments,
                retry = retry,
                beforeSend = { synchronized(open) { epoch == mine } },
            ) ?: return false
            val draft = RestoredDraft(text, attachments, skipped)
            handedOff = true
            holdUntilDone(key, mine) {
                when (val outcome = deferred.await()) {
                    SendOutcome.Delivered, SendOutcome.Cancelled -> Unit
                    is SendOutcome.Refused -> restoreReplacement(key, draft, mine)
                    is SendOutcome.Unanswered -> {
                        val pending = outcome.pending
                        val stillActive = {
                            synchronized(open) { epoch == mine } && (pending == null || pending.isCurrent())
                        }
                        launchWork(mine) {
                            val check = withTimeoutOrNull(replacementLookupTimeout) {
                                pollDelivery(machineId, sessionId, outcome.retry.messageId, keepChecking = stillActive)
                            } ?: if (stillActive()) DeliveryCheck.Unverified else null
                            when (check) {
                                null -> Unit
                                DeliveryCheck.Delivered -> pending?.clearIfCurrent()
                                DeliveryCheck.Unverified -> if (stillActive()) {
                                    restoreReplacement(key, draft.copy(retry = outcome.retry), mine)
                                }
                                DeliveryCheck.NotFound, DeliveryCheck.SessionGone ->
                                    if (pending == null || pending.clearIfCurrent()) restoreReplacement(key, draft, mine)
                            }
                        }
                    }
                }
            }
            return true
        } finally {
            if (!handedOff) unhold(key, mine)
        }
    }

    private fun restoreReplacement(key: Pair<String, String>, draft: RestoredDraft, mine: Int) = synchronized(open) {
        if (epoch != mine) return@synchronized
        val shownChat = open[key]?.takeIf { key in shown }
        if (shownChat != null) {
            restoreDraft(shownChat, draft)
        } else {
            refusedDrafts.getOrPut(key) { mutableListOf() }.add(draft)
        }
    }

    private fun restoreDraft(chat: ChatController, draft: RestoredDraft) {
        chat.restoreDraft(draft)
        draft.retry?.let { chat.noteUnverified(it.messageId, NOT_VERIFIED) }
    }

    private enum class DeliveryCheck { Delivered, NotFound, Unverified, SessionGone }

    private sealed interface PollOutcome {
        data class Settled(val check: DeliveryCheck?) : PollOutcome
        data object Disconnected : PollOutcome
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitReadyConnection(machineId: String): Pair<DaemonConnection, Int> =
        connections.map { it[machineId] }.distinctUntilChanged().flatMapLatest { connection ->
            connection?.state?.mapNotNull { state ->
                if (state is ConnectionState.Ready) connection to connection.readyStretch.value else null
            } ?: emptyFlow()
        }.first()

    private fun isSameReadyStretch(machineId: String, connection: DaemonConnection, stretch: Int): Boolean =
        connections.value[machineId] === connection &&
            connection.state.value is ConnectionState.Ready &&
            connection.readyStretch.value == stretch

    private suspend fun pollWhileReady(
        machineId: String,
        connection: DaemonConnection,
        stretch: Int,
        timeout: Duration?,
        block: suspend () -> PollOutcome,
    ): PollOutcome = coroutineScope {
        val result = CompletableDeferred<PollOutcome>()
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            combine(connections, connection.state, connection.readyStretch) { byMachine, state, current ->
                byMachine[machineId] === connection && state is ConnectionState.Ready && current == stretch
            }.first { !it }
            result.complete(PollOutcome.Disconnected)
        }
        val worker = if (result.isCompleted) {
            null
        } else {
            launch {
                try {
                    val outcome = if (timeout == null) {
                        block()
                    } else {
                        withTimeoutOrNull(timeout) { block() }
                            ?: if (isSameReadyStretch(machineId, connection, stretch)) PollOutcome.Settled(null) else PollOutcome.Disconnected
                    }
                    result.complete(outcome)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    result.completeExceptionally(e)
                }
            }
        }
        try {
            result.await()
        } finally {
            watcher.cancel()
            worker?.cancel()
        }
    }

    private suspend fun checkDelivered(
        connection: DaemonConnection,
        sessionId: String,
        bearer: String,
        messageId: String,
    ): DeliveryCheck {
        val loaded = connection.call(
            DaemonMethods.LoadSession,
            LoadSessionParams(sessionId, bearer, messageLimit = ChatController.MESSAGE_LIMIT),
            loadTimeout,
        )
        if (loaded.holdsExact(messageId)) return DeliveryCheck.Delivered
        if (!loaded.hasOlderMessages) return DeliveryCheck.NotFound
        var cursor = loaded.session.messages.firstOrNull()?.string("id") ?: return DeliveryCheck.Unverified
        val seen = mutableSetOf<String>()
        repeat(RECONCILE_MAX_PAGES) {
            if (!seen.add(cursor)) return DeliveryCheck.Unverified
            val page = try {
                connection.call(DaemonMethods.GetSessionMessages, GetSessionMessagesParams(sessionId, limit = RECONCILE_PAGE, cursor = cursor))
            } catch (e: DaemonError) {
                if (e.code == DaemonError.METHOD_NOT_FOUND || e.code == DaemonError.INVALID_PARAMS) return DeliveryCheck.Unverified
                throw e
            }
            if (page.messages.any { it.matchesMessageId(messageId) }) return DeliveryCheck.Delivered
            if (!page.hasMore) return DeliveryCheck.NotFound
            cursor = page.nextCursor?.takeIf { it.isNotEmpty() }
                ?: page.messages.firstOrNull()?.string("id")?.takeIf { it.isNotEmpty() }
                ?: return DeliveryCheck.Unverified
        }
        return DeliveryCheck.Unverified
    }

    private suspend fun pollDelivery(
        machineId: String,
        sessionId: String,
        messageId: String,
        connectedTimeout: Duration? = null,
        keepChecking: () -> Boolean,
    ): DeliveryCheck? {
        var forceRefresh = false
        var remaining = connectedTimeout
        suspend fun pollOnConnection(connection: DaemonConnection, stretch: Int): PollOutcome {
            while (true) {
                if (!keepChecking()) return PollOutcome.Settled(null)
                if (!isSameReadyStretch(machineId, connection, stretch)) return PollOutcome.Disconnected
                val credential = credentials.freshCredential(forceRefresh = forceRefresh)
                if (!isSameReadyStretch(machineId, connection, stretch)) return PollOutcome.Disconnected
                if (credential == null) {
                    delay(reconcileRetry)
                    continue
                }
                forceRefresh = false
                try {
                    return PollOutcome.Settled(checkDelivered(connection, sessionId, credential.bearer, messageId))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DaemonError) {
                    when (e.code) {
                        DaemonError.ENTITY_NOT_FOUND -> return PollOutcome.Settled(DeliveryCheck.SessionGone)
                        DaemonError.AUTHENTICATION_ERROR -> {
                            debug.record(Category.Sessions, "first message check auth failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                            forceRefresh = true
                        }
                        else -> {
                            debug.record(Category.Sessions, "first message check daemon error", data = buildJsonObject { put("code", e.code); put("message", describe(e)) }, error = e)
                        }
                    }
                    if (!isSameReadyStretch(machineId, connection, stretch)) return PollOutcome.Disconnected
                    delay(reconcileRetry)
                } catch (e: Exception) {
                    debug.record(Category.Sessions, "first message check failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                    if (!isSameReadyStretch(machineId, connection, stretch)) return PollOutcome.Disconnected
                    delay(reconcileRetry)
                }
            }
        }
        while (true) {
            if (!keepChecking()) return null
            val (connection, stretch) = awaitReadyConnection(machineId)
            if (!keepChecking()) return null
            if (!isSameReadyStretch(machineId, connection, stretch)) continue
            val budget = remaining
            if (budget != null && budget <= Duration.ZERO) return null
            val started = budget?.let { TimeSource.Monotonic.markNow() }
            val outcome = pollWhileReady(machineId, connection, stretch, budget) { pollOnConnection(connection, stretch) }
            if (budget != null && started != null) remaining = budget - started.elapsedNow()
            when (outcome) {
                is PollOutcome.Settled -> return outcome.check
                PollOutcome.Disconnected -> if (remaining != null && remaining <= Duration.ZERO) return null
            }
        }
    }

    /**
     * Asks [unknown]'s session whether the daemon has [turn]'s message once its machine connects.
     * Delivered only when the exact attempt id is found in the transcript, queue, or older history pages.
     * When [unknown.resume] is true (live `initialize_session` cutoff) and the session exists without the message,
     * opens that session and delivers once; otherwise never resends. Transient errors stay Unknown and retry later;
     * a missing session returns the prompt to New session with its machine and folder.
     */
    private fun reconcile(turn: FirstTurn, unknown: FirstTurnPhase.Unknown, mine: Int) = launchWork(mine) {
        var resumed: ChatController? = null
        var ownsGuard = true
        try {
            val check = pollDelivery(
                turn.machineId,
                unknown.sessionId,
                turn.attempt,
                connectedTimeout = loadTimeout.takeIf { unknown.resume },
            ) { stillUnknown(turn.attempt, mine) }
            if (check == null) {
                if (unknown.resume) {
                    synchronized(open) {
                        if (epoch == mine && allTurns.any { it.attempt == turn.attempt && it.phase is FirstTurnPhase.Unknown }) {
                            settleTurnLocked(turn.attempt, mine) { unknown.copy(error = START_CHECK_TIMEOUT) }
                            reconciling.remove(turn.attempt)
                            ownsGuard = false
                        }
                    }
                }
            } else if (check == DeliveryCheck.NotFound && unknown.resume) {
                resumed = openAndHold(turn, unknown.sessionId, mine, stillEligible = { it.phase is FirstTurnPhase.Unknown }, releaseReconciling = true)
                if (resumed != null) ownsGuard = false
            } else {
                val next: FirstTurnPhase? = when (check) {
                    DeliveryCheck.Delivered -> null
                    DeliveryCheck.NotFound -> FirstTurnPhase.Refused(unknown.sessionId, NOT_SENT)
                    DeliveryCheck.Unverified -> FirstTurnPhase.Refused(unknown.sessionId, NOT_VERIFIED)
                    DeliveryCheck.SessionGone -> FirstTurnPhase.Failed(
                        when {
                            unknown.created -> SESSION_GONE
                            unknown.resume -> START_INTERRUPTED
                            else -> NOT_STARTED
                        },
                    )
                }
                synchronized(open) {
                    if (epoch == mine && allTurns.any { it.attempt == turn.attempt && it.phase is FirstTurnPhase.Unknown }) {
                        settleTurnLocked(turn.attempt, mine) { next }
                        if (next is FirstTurnPhase.Refused) giveBackAttachmentsLocked(turn.attempt, turn.machineId to next.sessionId) else retryAttachments.remove(turn.attempt)
                        if (unknown.resume && (next == null || next is FirstTurnPhase.Refused)) _created.value = SessionKey(turn.machineId, unknown.sessionId)
                    }
                }
            }
        } finally {
            if (ownsGuard) {
                synchronized(open) {
                    if (epoch == mine && reconciling[turn.attempt] === coroutineContext[Job]) {
                        reconciling.remove(turn.attempt)
                    }
                }
            }
        }
        resumed?.let { deliverHeld(turn, unknown.sessionId, it, mine) }
    }

    /**
     * Called under [open]. A refused retry's attachments go back only to its chat while a screen shows it, under the same lock
     * as [close], so a chat left before the refusal does not take them with it as it closes. Otherwise they wait for [open].
     */
    private fun giveBackAttachmentsLocked(attempt: String, key: Pair<String, String>) {
        val chat = open[key]?.takeIf { key in shown } ?: return
        retryAttachments.remove(attempt)?.let(chat::restoreAttachments)
    }

    private fun stillUnknown(attempt: String, mine: Int): Boolean = synchronized(open) {
        epoch == mine && allTurns.any { it.attempt == attempt && it.phase is FirstTurnPhase.Unknown }
    }

    /** Moves [attempt] to the phase [next] gives, or drops it on null, holding the outcome in memory and retrying only disk commit on failure. */
    private fun settleTurn(attempt: String, mine: Int, next: (FirstTurn) -> FirstTurnPhase?) = synchronized(open) {
        if (epoch != mine) return@synchronized
        settleTurnLocked(attempt, mine, next)
    }

    /** Called under [open]. Updates in memory immediately so settled outcomes are never stranded, and schedules a disk-only retry if save fails. */
    private fun settleTurnLocked(attempt: String, mine: Int, next: (FirstTurn) -> FirstTurnPhase?) {
        if (allTurns.none { it.attempt == attempt }) return
        val updated = allTurns.mapNotNull { turn -> if (turn.attempt == attempt) next(turn)?.let { turn.copy(phase = it) } else turn }
        if (updated == allTurns) return
        settleLocked(updated, mine)
    }

    /** Called under [open]. Applies [next] in memory and flushes to disk, scheduling bounded disk-only retries if save fails. */
    private fun settleLocked(next: List<FirstTurn>, mine: Int) {
        allTurns = next
        if (firstTurns.save(next)) {
            flushJob?.cancel()
            flushJob = null
        } else {
            debug.record(Category.Sessions, "first turns save failed")
            scheduleFlushLocked(mine)
        }
        if (signedIn) _turns.value = visibleTurnsLocked()
    }

    /** Called under [open]. Strict transition used before starting a send; returns false if [attempt] is gone or disk commit fails. */
    private fun updateTurnStrictLocked(attempt: String, next: (FirstTurn) -> FirstTurnPhase?): Boolean {
        if (allTurns.none { it.attempt == attempt }) return false
        val updated = allTurns.mapNotNull { turn -> if (turn.attempt == attempt) next(turn)?.let { turn.copy(phase = it) } else turn }
        if (updated == allTurns) return true
        return persistStrictLocked(updated)
    }

    /** Called under [open]. Persists [next] before exposing it. Returns false without mutating on disk write failure. */
    private fun persistStrictLocked(next: List<FirstTurn>): Boolean {
        if (!firstTurns.save(next)) {
            debug.record(Category.Sessions, "first turns save failed")
            return false
        }
        flushJob?.cancel()
        flushJob = null
        allTurns = next
        if (signedIn) _turns.value = visibleTurnsLocked()
        return true
    }

    /** Called under [open]. Retries only the disk write of [allTurns] with bounded backoff, never repeating any RPC. */
    private fun scheduleFlushLocked(mine: Int) {
        if (flushJob?.isActive == true) return
        flushJob = scope.launch(work) {
            var delayMs = minOf(PERSIST_RETRY_INITIAL_MS, reconcileRetry.inWholeMilliseconds.coerceAtLeast(1L))
            repeat(PERSIST_RETRY_ATTEMPTS) {
                delay(delayMs)
                val done = synchronized(open) {
                    if (epoch != mine) return@synchronized true
                    if (firstTurns.save(allTurns)) {
                        flushJob = null
                        true
                    } else {
                        debug.record(Category.Sessions, "first turns flush retry failed")
                        false
                    }
                }
                if (done) return@launch
                delayMs = (delayMs * 2).coerceAtMost(PERSIST_RETRY_MAX_MS)
            }
            synchronized(open) {
                if (epoch == mine) flushJob = null
            }
        }
    }

    private fun visibleTurnsLocked(): List<FirstTurn> {
        val account = currentAccount ?: return allTurns
        return allTurns.filter { it.accountId == null || it.accountId == account }
    }

    private data class RetryContext(val chat: ChatController, val mine: Int, val delivering: FirstTurn, val previous: FirstTurn)

    private suspend fun initialize(
        connection: DaemonConnection,
        bearer: String,
        cwd: String,
        settings: SessionSettings?,
        sessionId: String,
    ): String {
        val started = System.nanoTime()
        val result = connection.call(
            DaemonMethods.InitializeSession,
            InitializeSessionParams(
                cwd = cwd,
                token = bearer,
                sessionId = sessionId,
                autonomyLevel = settings?.autonomyLevel?.ifEmpty { null },
                interactionMode = settings?.interactionMode?.ifEmpty { null },
                modelId = settings?.modelId?.ifEmpty { null },
                reasoningEffort = settings?.reasoningEffort?.ifEmpty { null },
            ),
        )
        debug.record(Category.Sessions, "initialize_session ok", data = buildJsonObject { put("ms", (System.nanoTime() - started) / 1_000_000) })
        return result.sessionId
    }

    companion object {
        val FIRST_TURN_WAIT = 3.minutes
        val RECONCILE_RETRY = 10.seconds
        val REPLACEMENT_LOOKUP_TIMEOUT = 30.seconds
        const val RECONCILE_PAGE = 100
        const val RECONCILE_MAX_PAGES = 50
        const val PERSIST_RETRY_ATTEMPTS = 8
        const val PERSIST_RETRY_INITIAL_MS = 250L
        const val PERSIST_RETRY_MAX_MS = 60_000L
        const val NOT_SENT = "The app closed before the message went out."
        const val NOT_STARTED = "The app closed before the session started."
        const val START_INTERRUPTED = "The connection was lost before the session started."
        const val START_CHECK_TIMEOUT = "The machine did not respond in time."
        const val NOT_VERIFIED = "Could not confirm whether this message was sent. Check the conversation before sending again."
        const val SESSION_GONE = "That session is no longer available on the machine."
        const val SAVE_FAILED = "Could not save the message on this phone."
    }
}

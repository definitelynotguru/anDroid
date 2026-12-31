package dev.parthd.android.chat

import dev.parthd.android.Hold
import dev.parthd.android.LatestQuery
import dev.parthd.android.MachineId
import dev.parthd.android.RequestKey
import dev.parthd.android.SessionKey
import dev.parthd.android.launchHeld
import dev.parthd.android.auth.CredentialSource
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
import dev.parthd.android.machines.missingFolderMessage
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.CallTimeoutException
import dev.parthd.protocol.CompactSessionParams
import dev.parthd.protocol.ConnectionLostException
import dev.parthd.protocol.CustomCommand
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ExecuteRewindParams
import dev.parthd.protocol.FactoryRestException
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
import dev.parthd.protocol.truncateCodePoints
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.RenameSessionParams
import dev.parthd.protocol.NotFoundKind
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.callOutcome
import dev.parthd.protocol.causeOrNull
import dev.parthd.protocol.describeFailure
import dev.parthd.protocol.runRpcOutcome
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
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
import kotlinx.coroutines.sync.Mutex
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

sealed interface ChatStatus {
    /** The machine has no Ready connection. The last transcript, if any, stays on screen. */
    data object Connecting : ChatStatus

    data object Loading : ChatStatus

    data object Ready : ChatStatus

    /** [gone] when the machine has no such session; [unreachable] when the failure is a connection or transport drop rather than a daemon refusal. */
    data class Failed(val message: String, val gone: Boolean = false, val unreachable: Boolean = false) : ChatStatus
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
    private val connections: StateFlow<Map<MachineId, ReadyStretch>>,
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
    private val onRetryUnknownFirstTurn: (attempt: String) -> Boolean = { true },
    private val onDiscardFirstTurn: (attempt: String) -> Boolean = { true },
    private val onSendReplacement: ((text: String, attachments: List<Attachment>, skipped: Skipped?, retry: RetryAttempt?) -> Boolean)? = null,
    private val loadTimeout: Duration = LOAD_TIMEOUT,
    private val putBackRetry: Duration = PUT_BACK_RETRY,
    private val beforeAttachPublish: (() -> Unit)? = null,
    private val beforeAttachReady: (() -> Unit)? = null,
    private val renameSequencer: RenameSequencer = RenameSequencer(),
    private val onArchiveRequest: ((taskId: Int) -> Unit)? = null,
    internal val thinkingClock: () -> Long = ::monotonicMillis,
) {
    internal val machineKey = MachineId(machineId)
    internal val key = SessionKey(machineKey, sessionId)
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
        val mine = pending.forSession(key)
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

    private val contextQuery = LatestQuery<ContextUsage>(scope, ContextUsage.Loading)
    val context: StateFlow<ContextUsage> = contextQuery.state

    val mentions = FileMentions(
        scope,
        list = { stretch().call(DaemonMethods.ListFiles, ListFilesParams(sessionId)).files },
        search = { stretch().call(DaemonMethods.SearchFiles, SearchFilesParams(sessionId, it, maxResults = MENTION_LIMIT)).files },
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

    private val _archiveGeneration = MutableStateFlow(0L)

    /** Incremented whenever this session is archived, so an open composer clears its pre-archive draft once. */
    val archiveGeneration: StateFlow<Long> = _archiveGeneration.asStateFlow()

    private val visibleLock = Any()
    private val visibleByTask = mutableMapOf<Int, Int>()

    internal val isVisible: Boolean get() = synchronized(visibleLock) { visibleByTask.isNotEmpty() }

    internal fun isVisibleIn(taskId: Int): Boolean {
        val task = taskId.coerceAtLeast(0)
        return synchronized(visibleLock) { (visibleByTask[task] ?: 0) > 0 }
    }

    internal fun markVisible(taskId: Int = 0): () -> Unit {
        val task = taskId.coerceAtLeast(0)
        synchronized(visibleLock) {
            visibleByTask[task] = (visibleByTask[task] ?: 0) + 1
        }
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                synchronized(visibleLock) {
                    val next = (visibleByTask[task] ?: 0) - 1
                    if (next <= 0) visibleByTask.remove(task) else visibleByTask[task] = next
                }
            }
        }
    }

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
        specHandoffs.pending.map { key in it }.stateIn(scope, SharingStarted.Eagerly, false)

    val legacyOverrides: StateFlow<List<String>> =
        legacy.byMachine.map { it[machineKey] }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val restoredLock = Any()
    private val _restoredDrafts = MutableStateFlow<List<RestoredDraft>>(emptyList())

    /** Restored drafts waiting to enter the composer, in arrival order. */
    val restoredDrafts: StateFlow<List<RestoredDraft>> = _restoredDrafts.asStateFlow()

    val changes = ChangesController(sessionId, { stretch().connection }, scope, debug)

    private class TaskFiles(val controller: FilesController, val job: Job)

    private val sessionFolder: Flow<String?> = session.map { it.cwd }.distinctUntilChanged()

    private val filesByTask = ConcurrentHashMap<Int, TaskFiles>()

    /** The Files tab scoped to [taskId], keeping two tasks viewing one session on separate editors and restore slots. */
    fun filesFor(taskId: Int): FilesController {
        val key = taskId.coerceAtLeast(0)
        return filesByTask.computeIfAbsent(key) {
            val childJob = SupervisorJob(scope.coroutineContext.job)
            val childScope = CoroutineScope(scope.coroutineContext + childJob)
            TaskFiles(
                FilesController(sessionId, { stretch().connection }, ready = _status.map { it == ChatStatus.Ready }, scope = childScope, debug = debug, folder = sessionFolder),
                childJob,
            )
        }.controller
    }

    internal fun requestArchiveLeave(taskId: Int): Boolean {
        val existing = filesByTask[taskId.coerceAtLeast(0)]?.controller ?: return true
        return existing.requestLeave(SessionExit.Archive)
    }

    internal fun hasUnsavedFileEdits(excludingTaskId: Int? = null): Boolean {
        val excluded = excludingTaskId?.coerceAtLeast(0)
        return filesByTask.any { (task, entry) ->
            (excluded == null || task != excluded) && entry.controller.hasPendingUnsavedEdit()
        }
    }

    internal fun releaseFiles(taskId: Int) {
        filesByTask.remove(taskId.coerceAtLeast(0))?.job?.cancel()
    }

    internal fun fileTaskIds(): Set<Int> = filesByTask.keys.toSet()

    val files: FilesController get() = filesFor(0)

    private val stretches: Flow<ReadyStretch?> = connections.map { it[machineKey] }.distinctUntilChanged()
    private val loadedStretch = MutableStateFlow<ReadyStretch?>(null)

    val terminals = TerminalController(
        sessionId,
        connections = stretches,
        ready = loadedStretch,
        scope = scope,
        debug = debug,
        folder = sessionFolder,
        currentFolder = { session.value.cwd },
        closeScope = parent,
    )

    private val _draft = MutableStateFlow(AttachmentDraft())

    /** What the composer will send with the next message. It lives here so a rotation keeps it. */
    val draft: StateFlow<AttachmentDraft> = _draft.asStateFlow()

    private val attachmentEditListeners = CopyOnWriteArrayList<() -> Unit>()

    internal fun onAttachmentEdit(listener: () -> Unit): () -> Unit {
        attachmentEditListeners += listener
        return { attachmentEditListeners -= listener }
    }

    private fun notifyAttachmentEdit() = attachmentEditListeners.forEach { it() }

    private class Pick(
        val resolve: () -> List<PickedFile>,
        val hold: Hold,
        val onAdded: () -> Unit = {},
    )

    // One consumer takes picks in the order they were made. A coroutine per pick would race for the draft.
    private val picks = Channel<Pick>(Channel.UNLIMITED) { it.hold.close() }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            specHandoffs.created.collect { (from, handoff) -> if (from == key) _handoffs.trySend(handoff) }
        }
        scope.launchHeld(Hold.once { picks.cancel() }, attachContext) {
            for (pick in picks) {
                pick.hold.use {
                    @Suppress("SilentBroadCatch")
                    try {
                        take(pick.resolve, pick.onAdded)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        debug.record(Category.Sessions, "attachment pick failed", error = e)
                    }
                }
            }
        }
    }

    /** Encodes [picked] off the main thread and adds what passes to [draft]. Picks are taken in order. */
    fun attach(picked: List<PickedFile>) = attachLater { picked }

    /** As [attach], but [resolve] runs off the main thread too, since a slow provider's metadata query would block it. */
    fun attachLater(resolve: () -> List<PickedFile>) = attachLater(resolve, {})

    /** As [attachLater], and [release] runs once the pick is read, skipped, failed, or dropped with the chat. */
    fun attachLater(resolve: () -> List<PickedFile>, release: () -> Unit) = attachLater(resolve, release) {}

    internal fun attachLater(
        resolve: () -> List<PickedFile>,
        release: () -> Unit,
        onAdded: () -> Unit,
    ) {
        val hold = Hold.once(release)
        _draft.update { it.copy(pending = it.pending + 1) }
        // A closed channel does not hand a failed trySend to onUndeliveredElement.
        if (picks.trySend(Pick(resolve, hold, onAdded)).isFailure) hold.close()
    }

    private fun take(resolve: () -> List<PickedFile>, onAdded: () -> Unit) {
        val added = mutableListOf<Attachment>()
        val addedPickIndices = mutableListOf<Int>()
        val skips = mutableListOf<IndexedValue<SkippedFile>>()
        try {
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
                    addedPickIndices += index
                }
            }
        } finally {
            var changed = false
            try {
                _draft.update {
                    val all = it.items + added
                    val (kept, over) = fitted(all)
                    val dropped = all.filterNot { item -> item in kept }
                    val limited = dropped.zip(over.files) { item, file -> IndexedValue(addedPickIndices.getOrElse(added.indexOf(item)) { -1 }, file) }
                    val skipped = Skipped((skips + limited).sortedBy { s -> s.index }.map { s -> s.value })
                    changed = kept != it.items
                    it.copy(items = kept, skipped = skipped.takeUnless { s -> s.none })
                }
                if (changed) {
                    onAdded()
                    notifyAttachmentEdit()
                }
            } finally {
                _draft.update { it.copy(pending = it.pending - 1) }
            }
        }
    }

    /** A change to the attachments clears the skip notice, which spoke of the set before it. */
    fun addAttachments(attachments: List<Attachment>) {
        if (attachments.isEmpty()) return
        notifyAttachmentEdit()
        _draft.update { it.copy(items = it.items + attachments, skipped = null) }
    }

    fun removeAttachment(id: String): Boolean {
        var removed = false
        _draft.update { draft ->
            val items = draft.items.filterNot { it.id == id }
            removed = items.size != draft.items.size
            if (!removed) draft else draft.copy(items = items, skipped = null)
        }
        if (removed) notifyAttachmentEdit()
        return removed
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
        val stretch = readyStretch()
        if (stretch == null || state.value.working) return false
        val prompt = gitActionPrompt(action, diff, state.value.cwd) ?: return false
        if (!gitActionInFlight.compareAndSet(false, true)) return false
        gitActionTurn.set(true)
        val id = UUID.randomUUID().toString()
        onTurnStarted()
        val started = AtomicBoolean(false)
        scope.launchHeld(
            Hold.once {
                if (!started.get()) gitActionTurn.set(false)
                gitActionInFlight.set(false)
            },
        ) {
            started.set(
                failInto("git/$id", keep = true) {
                    stretch.call(
                        DaemonMethods.AddUserMessage,
                        AddUserMessageParams(sessionId, gitActionMarker(action), messageId = id, skipAgentLoop = true, visibility = "user_only"),
                    )
                    // The daemon has no call that removes the marker, so a failed prompt is reported instead.
                    try {
                        stretch.call(DaemonMethods.AddUserMessage, AddUserMessageParams(sessionId, prompt, visibility = "llm_only"))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw IOException("$GIT_ACTION_NOT_STARTED ${describe(e)}", e)
                    }
                    // Working only flips when the daemon's events arrive, so the guard holds until then.
                    withTimeoutOrNull(TURN_START_TIMEOUT_MS) { session.first { it.working } }
                },
            )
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

    fun retryUnknownFirstTurn(attempt: String): Boolean = onRetryUnknownFirstTurn(attempt)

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
        val stretch = readyStretch() ?: return Submitted.NotSent
        when (call.action) {
            BuiltInAction.Compress -> if (!compress(stretch, call.args)) return Submitted.NotSent
            BuiltInAction.Context -> {
                loadContext(stretch)
                return Submitted.OpenContext
            }
            BuiltInAction.Rename -> {
                if (call.args.isEmpty()) return Submitted.NeedsTitle
                rename(call.args, stretch)
            }
            BuiltInAction.Fork -> fork(stretch = stretch)
        }
        return Submitted.Sent
    }

    /** Retries a recovered first turn shown outside the composer without taking the user's current draft or attachments. */
    fun retryFirstTurn(attempt: String, text: String): Submitted {
        if (readyStretch() == null) return Submitted.NotSent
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
        if (readyStretch() == null) return Submitted.NotSent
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

    private fun compress(stretch: ReadyStretch, instructions: String): Boolean {
        if (!_compaction.compareAndSet(Compaction.Idle, Compaction.Running)) return false
        onTurnStarted()
        val removed = AtomicReference<Int?>(null)
        scope.launchHeld(Hold.once { _compaction.value = removed.get()?.let(Compaction::Done) ?: Compaction.Idle }) {
            failInto("compress/${UUID.randomUUID()}", keep = true) {
                removed.set(stretch.call(DaemonMethods.CompactSession, CompactSessionParams(sessionId, instructions.ifEmpty { null }), COMPACT_TIMEOUT).removedCount)
            }
        }
        return true
    }

    internal fun markRenamed(title: String) {
        session.update { it.copy(title = title) }
    }

    internal fun markArchived(notify: Boolean = true) {
        _archiveGeneration.update { it + 1 }
        _draft.update { it.copy(items = emptyList(), skipped = null) }
        synchronized(restoredLock) { _restoredDrafts.value = emptyList() }
        if (notify) _archived.trySend(Unit)
    }

    internal fun notifyArchived() {
        _archived.trySend(Unit)
    }

    /** `daemon.rename_session`. A refusal shows as an error row in the transcript. */
    fun rename(title: String) = rename(title, readyStretch())

    private fun rename(title: String, stretch: ReadyStretch?) {
        val ticket = renameSequencer.nextTicket(key)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            renameSequencer.run(ticket, Unit) { isCurrent ->
                try {
                    val active = stretch ?: stretch()
                    val renamed = active.call(DaemonMethods.RenameSession, RenameSessionParams(sessionId, title)).success
                    if (!renamed) throw IllegalStateException(FAILED_TO_RENAME)
                    markRenamed(title)
                    onRenamed(title)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isCurrent()) recordFailure("rename/${UUID.randomUUID()}", keep = true, e)
                }
            }
        }
        job.invokeOnCompletion { renameSequencer.retire(ticket) }
        if (!job.start()) renameSequencer.retire(ticket)
    }

    /**
     * Without a title the daemon gives the copy this session's, so the two read the same on Home (measured, droid 1.4.1).
     * [onForked] runs before [_forks] emits so navigating away and closing this controller cannot cancel it.
     */
    fun fork(title: String = forkTitle(session.value.title)) = fork(title, readyStretch())

    private fun fork(title: String = forkTitle(session.value.title), stretch: ReadyStretch?) {
        if (_forking.getAndUpdate { true }) return
        scope.launchHeld(Hold.once { _forking.value = false }) {
            failInto("fork/${UUID.randomUUID()}", keep = true) {
                val active = stretch ?: stretch()
                val created = active.call(DaemonMethods.ForkSession, ForkSessionParams(sessionId, title)).newSessionId
                onForked(created, title, session.value.cwd)
                _forks.send(Forked(created, title))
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
        val stretch = readyStretch()
        if (message.pending || stretch == null || session.value.working || _compaction.value == Compaction.Running) return false
        if (_rewind.getAndUpdate { if (it == Rewind.Running) it else Rewind.Running } == Rewind.Running) return false
        val settled = AtomicBoolean(false)
        scope.launchHeld(Hold.once { if (!settled.get()) _rewind.compareAndSet(Rewind.Running, Rewind.Idle) }) {
            try {
                val title = session.value.title?.takeIf { it.isNotBlank() } ?: UNTITLED
                val created = stretch.call(DaemonMethods.ExecuteRewind, ExecuteRewindParams(sessionId, message.key, forkTitle = title)).newSessionId
                // Desktop archives with force. Without it the daemon refuses a session whose turn runs
                // (-32006), which the cached working state cannot rule out once a reconnect delays the call.
                if (_compaction.value != Compaction.Running) {
                    when (val outcome = stretch.connection.callOutcome(DaemonMethods.ArchiveSession, ArchiveSessionParams(sessionId))) {
                        is RpcOutcome.Ok -> outcome.value.takeIf { it.success }?.let { onArchived(it.archivedAt) }
                        is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                            recordOutcomeFailure("archive_session", debug, outcome)
                    }
                }
                settled.set(true)
                _rewind.value = Rewind.Idle
                _rewinds.send(Rewound(created, message.text))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "execute_rewind failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                settled.set(true)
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
        restoreDraft(RestoredDraft(text))
    }

    /**
     * `daemon.archive_session` without `force`, so the daemon refuses a session whose turn is still
     * running, and the refusal shows in the transcript.
     */
    fun archive(taskId: Int = 0) {
        val delegate = onArchiveRequest
        if (delegate != null) {
            delegate(taskId.coerceAtLeast(0))
            return
        }
        scope.launch {
            failInto("archive/${UUID.randomUUID()}", keep = true) {
                val result = stretch().call(DaemonMethods.ArchiveSession, ArchiveSessionParams(sessionId))
                if (!result.success) throw IllegalStateException(FAILED_TO_ARCHIVE)
                markArchived(notify = true)
                onArchived(result.archivedAt)
            }
        }
    }

    internal fun recordArchiveFailure(message: String) {
        recordFailure("archive/${UUID.randomUUID()}", keep = true, IllegalStateException(message))
    }

    /** The machine's droid version from `daemon.connection_status`, null until it arrives. */
    val daemonVersion: StateFlow<String?> = connections
        .map { it[machineKey]?.connection }
        .distinctUntilChanged()
        .flatMapLatest { it?.connectionStatus ?: flowOf(null) }
        .map { it?.droidCLIVersion }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Called once the screen has shown [done], so a recreated screen does not show it again. */
    fun acknowledgeCompaction(done: Compaction.Done) {
        _compaction.compareAndSet(done, Compaction.Idle)
    }

    fun loadContext() = loadContext(readyStretch())

    private fun loadContext(stretch: ReadyStretch?) {
        contextQuery.run(onStart = { ContextUsage.Loading }) { ticket ->
            val outcome = runRpcOutcome { (stretch ?: stretch()).call(DaemonMethods.GetContextBreakdown, SessionIdParams(sessionId)) }
            val next = when (outcome) {
                is RpcOutcome.Ok -> ContextUsage.Loaded(outcome.value)
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    recordOutcomeFailure("get_context_breakdown", debug, outcome)
                    ContextUsage.Failed
                }
            }
            ticket.commit { next }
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

    private fun post(
        text: String,
        attachments: List<Attachment>,
        messageId: String? = null,
        retry: RetryAttempt? = null,
        beforeSend: () -> Boolean = { true },
        onRefused: (text: String, reason: String, retry: RetryAttempt?) -> Unit,
    ): Deferred<SendOutcome>? {
        val message = text.trim()
        if (message.isEmpty() && attachments.isEmpty()) return null
        val stretch = readyStretch() ?: return null
        val images = imageSources(attachments)
        val files = fileSources(attachments)
        val fingerprint = sendFingerprint(message, images, files)
        val durable = messageId != null
        val earlier = if (durable) null else retry?.takeIf { it.fingerprint == fingerprint }?.messageId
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
            val delivered = failInto(id, keep = true) {
                try {
                    stretch.call(DaemonMethods.AddUserMessage, params, requestId = requestId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reason = describe(e)
                    // Without an answer the daemon may have taken it, and it admits a messageId only once.
                    if (e !is DaemonError && (e !is NotConnectedException || earlier != null)) answered = false
                    throw e
                }
            }
            if (delivered) return@async SendOutcome.Delivered
            ownSends.remove(requestId)
            val attempt = if (answered) null else RetryAttempt(id, fingerprint)
            onRefused(message, reason, attempt)
            if (attempt == null) SendOutcome.Refused(reason) else SendOutcome.Unanswered(reason, attempt)
        }
    }

    /**
     * Sends a mission's [text] once its folder is checked, since an orchestrator in a folder its
     * machine reports gone dies on its first tool call. A check that cannot run does not hold it.
     */
    fun resume(text: String, onRefused: (reason: String) -> Unit): Boolean {
        val folder = missionFolder
        if (folder == null || readyStretch() == null) return send(text) { _, reason -> onRefused(reason) }
        // Taken before the folder check, which the user may not wait out in the app.
        onTurnStarted()
        scope.launch {
            val stretch = connections.value[machineKey]
            if (stretch != null && checkFolder(stretch, folder) == false) {
                onRefused("")
                return@launch
            }
            if (!send(text) { _, reason -> onRefused(reason) }) onRefused("The machine is not connected.")
        }
        return true
    }

    private suspend fun checkFolder(stretch: ReadyStretch, folder: String): Boolean? {
        val exists = folderExists(stretch, folder, debug) ?: return null
        _missingFolder.value = if (exists) null else folder
        return exists
    }

    /**
     * This phone's interrupts until their answer passes in the event stream. The daemon drains the
     * queue before it answers, so a drain that comes while one is listed is this phone's Stop.
     */
    private val interrupts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    internal var beforeInterruptCallForTest: (() -> Unit)? = null

    fun stop() {
        if (_status.value != ChatStatus.Ready) return
        val requestId = UUID.randomUUID().toString()
        scope.launch {
            failInto("interrupt/$requestId") {
                val active = readyStretch() ?: throw IOException("The machine is not connected.")
                // Listed before sending so a quick drain is matched; removed if rejected before mark registration.
                interrupts += requestId
                beforeInterruptCallForTest?.invoke()
                try {
                    active.callMarked(DaemonMethods.InterruptSession, SessionIdParams(sessionId), sessionId, requestId = requestId)
                } catch (e: NotConnectedException) {
                    interrupts -= requestId
                    throw e
                }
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

    private fun applyQueuedDiscard(event: SessionEvent.QueuedMessagesDiscarded) {
        giveBack(event.drained, if (interrupts.isNotEmpty()) event.handedBack else emptyList())
        session.update { reduce(it, event, thinkingClock()) }
    }

    private fun applyQueuedHandBack(event: SessionEvent.QueuedMessageHandedBack) {
        val back = SessionEvent.DiscardedMessage(event.requestId, event.text)
        giveBack(listOf(event.requestId), listOfNotNull(back.takeIf { ownSends.containsKey(event.requestId) }))
        session.update { reduce(it, event, thinkingClock()) }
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
        connections.value[machineKey]?.let { legacy.keep(machineKey, it, model.id) }
        setModel(model)
    }

    /** The reasoning meter's tap: the current model's next effort. */
    fun cycleReasoningEffort() {
        val settings = session.value.settings ?: return
        val model = _models.value.firstOrNull { it.id == settings.modelId } ?: return
        val next = nextEffort(settings.reasoningEffort, model.supportedReasoningEfforts) ?: return
        if (next != settings.reasoningEffort) updateSettings(UpdateSessionSettingsParams(sessionId, reasoningEffort = next))
    }

    fun setReasoningEffort(effort: String) {
        val settings = session.value.settings ?: return
        val model = _models.value.firstOrNull { it.id == settings.modelId } ?: return
        if (effort !in model.supportedReasoningEfforts || effort == settings.reasoningEffort) return
        updateSettings(UpdateSessionSettingsParams(sessionId, reasoningEffort = effort))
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
        val requestKey = RequestKey(machineKey, requestId)
        if (answer.clientStartsHandoffSession != true) return broker.answer(requestKey, answer)
        val handoffId = specHandoffs.ask(key)
        return broker.answer(requestKey, answer.copy(specHandoffId = handoffId)).also { sent ->
            if (!sent) specHandoffs.forget(key, handoffId)
        }
    }

    /**
     * Sends [text] once the session has loaded, for the first message of a session New session or a
     * spec handoff made. A failed load or a refusal puts it in the composer instead, as any refused
     * send does. [onSettled] hears whether the daemon took it once it has answered.
     */
    fun sendWhenReady(text: String, hold: Hold = Hold.NoOp, onSettled: (delivered: Boolean) -> Unit = {}) {
        scope.launchHeld(hold) {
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
     * to the composer, since the caller keeps the message. [onSending] persists Delivering and checks whether the session closed before sending;
     * [beforeSend] re-checks inside the launched coroutine right before the RPC.
     */
    internal suspend fun deliverFirst(
        text: String,
        messageId: String,
        wait: Duration,
        onSending: () -> DeliverGate,
        beforeSend: () -> Boolean = { true },
        onWaiting: () -> Unit = {},
    ): SendOutcome {
        var notifiedWaiting = false
        val loaded = withTimeoutOrNull(wait) {
            combine(_status, loadedStretch, connections) { status, stretch, map ->
                if (!notifiedWaiting) {
                    notifiedWaiting = true
                    onWaiting()
                }
                when {
                    status is ChatStatus.Failed -> status
                    status == ChatStatus.Ready && stretch != null && stretch.isActive && map[machineKey] === stretch -> status
                    else -> null
                }
            }.first { it != null }
        } ?: return SendOutcome.Refused("The session did not load.")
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
        if (draft.text.isEmpty() && draft.attachments.isEmpty() && draft.skipped == null && draft.retry == null) return
        _restoredDrafts.update { it + draft }
    }

    internal fun takeRestoredDraft(): RestoredDraft? = synchronized(restoredLock) {
        val next = _restoredDrafts.value.firstOrNull() ?: return null
        var applied = false
        _draft.update { draft ->
            if (draft.items.isNotEmpty() || draft.pending > 0) {
                applied = false
                draft
            } else {
                applied = true
                if (next.attachments.isEmpty() && next.skipped == null) {
                    draft
                } else {
                    val (kept, over) = fitted(next.attachments)
                    val notice = listOfNotNull(next.skipped, over).reduce(Skipped::plus)
                    draft.copy(items = kept, skipped = notice.takeUnless { it.none })
                }
            }
        }
        if (!applied) return null
        _restoredDrafts.update { it.drop(1) }
        next
    }

    internal fun drainRestoredDrafts(): List<RestoredDraft> = synchronized(restoredLock) {
        _restoredDrafts.getAndUpdate { emptyList() }
    }

    internal fun restoreAttachments(attachments: List<Attachment>, skipped: Skipped? = null) = restore(attachments, skipped)

    internal fun noteUnverified(messageId: String, message: String) = synchronized(settingsLock) {
        val current = session.value
        if (current.items.any { it.key == messageId } || current.queued.any { it.id == messageId }) return@synchronized
        val error = TranscriptItem.Error("error/$messageId", message)
        failedSends = failedSends.filterNot { it.key == error.key } + error
        session.update { state -> state.copy(items = state.items.filterNot { it.key == error.key } + error) }
    }

    fun answer(requestId: String, answer: AskUserAnswer) = broker.answer(RequestKey(machineKey, requestId), answer)

    fun close() {
        scope.cancel()
        picks.cancel()
    }

    internal suspend fun awaitClosed() {
        scope.coroutineContext.job.join()
    }

    /**
     * Shown at once, so a second tap on a cycling chip steps from the new value. The settings shown
     * are the daemon's plus every tap it has not answered yet, in tap order, so a refusal drops only
     * its own tap. Callers read [session], since [state] trails it by a dispatch and a quick second
     * tap would repeat the first. A tap while the session is not Ready sends nothing.
     */
    private fun updateSettings(params: UpdateSessionSettingsParams) {
        val stretch = synchronized(settingsLock) {
            val active = readyStretch()
            if (confirmedSettings == null || active == null) return
            pendingSettings.addLast(params)
            showSettingsLocked()
            active
        }
        settingsUpdates.trySend(stretch to params)
    }

    private val settingsLock = Any()

    // Leaf lock (never calls into DaemonConnection, never emits StateFlow, never acquires settingsLock/endLock)
    // serializing attachment desired status and synchronous stretch-end clearing.
    private val statusLock = Any()
    private var publishedStretch: ReadyStretch? = null
    private var activeStretch: ReadyStretch? = null
    private var desiredLoadedStretch: ReadyStretch? = null
    private var desiredStatus: ChatStatus = ChatStatus.Connecting
    private var desiredVersion: Long = 0L
    private var emittedVersion: Long = 0L
    private var statusPublishing: Boolean = false

    private fun setDesiredStatusLocked(stretch: ReadyStretch?, active: Boolean, status: ChatStatus) {
        publishedStretch = stretch
        activeStretch = if (active) stretch else null
        desiredLoadedStretch = if (active) stretch else null
        desiredStatus = status
        desiredVersion++
    }

    private fun drainStatus() {
        while (true) {
            val targetStretch: ReadyStretch?
            val targetStatus: ChatStatus
            val targetVersion: Long
            synchronized(statusLock) {
                if (statusPublishing || emittedVersion == desiredVersion) return
                statusPublishing = true
                targetStretch = desiredLoadedStretch
                targetStatus = desiredStatus
                targetVersion = desiredVersion
            }
            var completed = false
            try {
                if (targetStatus == ChatStatus.Ready) {
                    loadedStretch.value = targetStretch
                    _status.value = targetStatus
                } else {
                    _status.value = targetStatus
                    loadedStretch.value = targetStretch
                }
                completed = true
            } finally {
                val more = synchronized(statusLock) {
                    if (completed) emittedVersion = targetVersion
                    statusPublishing = false
                    emittedVersion != desiredVersion
                }
                if (!more) return
            }
        }
    }

    private fun publishStatus(stretch: ReadyStretch?, active: Boolean, status: ChatStatus) {
        synchronized(statusLock) { setDesiredStatusLocked(stretch, active, status) }
        drainStatus()
    }

    private fun clearIfPublished(stretch: ReadyStretch) {
        val changed = synchronized(statusLock) {
            if (publishedStretch === stretch) {
                setDesiredStatusLocked(stretch = null, active = false, status = ChatStatus.Connecting)
                true
            } else {
                false
            }
        }
        if (changed) drainStatus()
    }

    private fun readyStretch(): ReadyStretch? = synchronized(statusLock) {
        activeStretch?.takeIf { it.isActive && connections.value[machineKey] === it && desiredStatus == ChatStatus.Ready }
    }

    private var confirmedSettings: SessionSettings? = null

    private val pendingSettings = ArrayDeque<UpdateSessionSettingsParams>()

    private fun shownSettingsLocked(): SessionSettings? =
        pendingSettings.fold(confirmedSettings) { settings, params -> settings?.applying(params) }

    private fun showSettingsLocked() {
        val shown = shownSettingsLocked()
        session.update { it.copy(settings = shown) }
    }

    private fun answered(accepted: Boolean) = synchronized(settingsLock) {
        val params = pendingSettings.removeFirst()
        if (accepted) confirmedSettings = confirmedSettings?.applying(params)
        showSettingsLocked()
    }

    private fun confirmSettings(patch: SessionEvent.SettingsPatch) = synchronized(settingsLock) {
        confirmedSettings = confirmedSettings?.let { merge(it, patch) }
        showSettingsLocked()
    }

    private val settingsUpdates = Channel<Pair<ReadyStretch, UpdateSessionSettingsParams>>(Channel.UNLIMITED).also { updates ->
        scope.launch {
            for ((stretch, params) in updates) {
                failInto("settings/${UUID.randomUUID()}") {
                    try {
                        stretch.call(DaemonMethods.UpdateSessionSettings, params)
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

    private fun stretch(): ReadyStretch = connections.value[machineKey] ?: throw IOException("The machine is not connected.")

    private suspend fun failInto(id: String, keep: Boolean = false, block: suspend () -> Unit): Boolean {
        try {
            block()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordFailure(id, keep, e)
            return false
        }
    }

    private fun recordFailure(id: String, keep: Boolean, error: Exception) {
        val message = describe(error)
        debug.record(Category.Sessions, "chat call failed", data = buildJsonObject { put("message", message) }, error = error)
        synchronized(settingsLock) {
            if (keep) failedSends = failedSends.filterNot { it.key == "error/$id" } + TranscriptItem.Error("error/$id", message)
            session.update { unsent(it, id, message) }
        }
    }

    /** [events] is the connection's events for this session, and outlives the attachment, so a drain it did not get to reaches the next one. */
    private suspend fun attach(stretch: ReadyStretch, events: SessionEvents) {
        var endHandle: kotlinx.coroutines.DisposableHandle? = null
        try {
            attachOnStretch(stretch, events) { endHandle = it }
        } finally {
            endHandle?.dispose()
        }
    }

    private suspend fun attachOnStretch(
        stretch: ReadyStretch,
        events: SessionEvents,
        registerEndHandle: (kotlinx.coroutines.DisposableHandle) -> Unit,
    ) = coroutineScope {
        val connection = stretch.connection
        publishStatus(stretch = null, active = false, ChatStatus.Loading)
        if (_models.value.isEmpty()) {
            launch { _models.value = listModels(stretch, debug) ?: return@launch }
        }
        launch { legacy.load(machineKey, stretch) }
        // Owned before load_session goes out, since the sheet turns editable at the load's echo. A change
        // that already holds it goes out first, so the echo and the put back carry it.
        val outcome = CompletableDeferred<LoadOutcome?>()
        val turnTaken = CompletableDeferred<Unit>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            missionSettingsTurn(connections, key).withLock {
                turnTaken.complete(Unit)
                val load = try {
                    outcome.await()
                } catch (e: CancellationException) {
                    // A close after the load answered still owes what the daemon dropped, so the next load puts it back.
                    if (outcome.isCompleted) outcome.getCompleted()?.let { owe(connection, it) }
                    throw e
                } ?: return@withLock
                putBackSettings(stretch, owe(connection, load) ?: return@withLock)
            }
        }
        turnTaken.await()
        val started = System.nanoTime()
        val loadOutcome = runRpcOutcome {
            val credential = credentials.freshCredential(forceRefresh = false) ?: throw IOException(SIGNED_OUT_MESSAGE)
            specHandoffs.pending.value[key] to
                stretch.callMarked(DaemonMethods.LoadSession, LoadSessionParams(sessionId, credential.bearer, messageLimit = messageLimit), sessionId, loadTimeout)
        }
        val (handoffBeforeLoad, marked) = when (loadOutcome) {
            is RpcOutcome.Ok -> loadOutcome.value
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                val message = loadOutcome.describeFailure()
                recordOutcomeFailure("load_session", debug, loadOutcome)
                val gone = loadOutcome is RpcOutcome.NotFound && loadOutcome.kind == NotFoundKind.Entity
                val unreachable = loadOutcome is RpcOutcome.Transient && (loadOutcome.cause as? Exception)?.let(::isUnreachableLoadError) == true
                val handle = synchronized(settingsLock) {
                    stretch.runWhileActive(onEnd = { clearIfPublished(stretch) }) {
                        if (connections.value[machineKey] !== stretch || !coroutineContext.isActive) {
                            throw CancellationException("connection left ready stretch")
                        }
                        synchronized(statusLock) {
                            setDesiredStatusLocked(stretch, active = false, ChatStatus.Failed(message, gone, unreachable))
                        }
                    }
                } ?: throw CancellationException("connection left ready stretch")
                registerEndHandle(handle)
                sessionGone(connection, key).value = message.takeIf { gone }
                drainStatus()
                outcome.complete(null)
                settleUntilCancelled(events)
            }
        }
        val loaded = marked.result
        val fresh = initialState(loaded)
        val olderPlanNeeded = fresh.settledPlan == null && loaded.hasOlderMessages
        val settled = ownSends.keys - fresh.queued.mapNotNull { it.requestId }.toSet()
        val deliveredErrorKeys = fresh.items.mapTo(HashSet()) { "error/${it.key}" } + fresh.queued.map { "error/${it.id}" }
        beforeAttachPublish?.invoke()
        val handle = synchronized(settingsLock) {
            if (!stretch.isActive || connections.value[machineKey] !== stretch || !coroutineContext.isActive) {
                throw CancellationException("connection left ready stretch")
            }
            confirmedSettings = loaded.settings
            val kept = failedSends.filterNot { it.key in deliveredErrorKeys }
            val items = mergeThinkingTiming(
                previous = session.value.items,
                fresh = keptInPlace(session.value.items, fresh.items, kept, wholeHistory = !loaded.hasOlderMessages),
            )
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
            if (shownLinks == null) shownLinks = pullRequestLinksIn(fresh.items)
            beforeAttachReady?.invoke()
            stretch.runWhileActive(onEnd = { clearIfPublished(stretch) }) {
                if (connections.value[machineKey] !== stretch || !coroutineContext.isActive) {
                    throw CancellationException("connection left ready stretch")
                }
                synchronized(statusLock) {
                    setDesiredStatusLocked(stretch, active = true, ChatStatus.Ready)
                }
            }
        } ?: throw CancellationException("connection left ready stretch")
        registerEndHandle(handle)
        sessionGone(connection, key).value = null
        drainStatus()
        debug.record(Category.Sessions, "load_session ok", data = buildJsonObject {
            put("messages", loaded.session.messages.size)
            put("ms", (System.nanoTime() - started) / 1_000_000)
            put("workingState", loaded.workingState)
            put("pendingPermissions", loaded.pendingPermissions.size)
        })
        if (olderPlanNeeded) {
            launch {
                when (val foundOutcome = runRpcOutcome { olderPlan(stretch, loaded.session.messages) }) {
                    is RpcOutcome.Ok -> foundOutcome.value?.let { found -> session.update { it.copy(olderPlan = found) } }
                    is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                        recordOutcomeFailure("get_session_messages", debug, foundOutcome)
                }
            }
        }
        // Skills can change while disconnected, and no event reports them, so every stretch asks again.
        launch {
            when (val skillsOutcome = stretch.callOutcome(DaemonMethods.ListSkills, SessionIdParams(sessionId))) {
                is RpcOutcome.Ok -> _skills.value = skillsOutcome.value.skills
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                    recordOutcomeFailure("list_skills", debug, skillsOutcome)
            }
        }
        if (_commands.value == null) {
            launch {
                _commands.value = when (val commandsOutcome = stretch.callOutcome(DaemonMethods.ListCommands, SessionIdParams(sessionId))) {
                    is RpcOutcome.Ok -> commandsOutcome.value.commands
                    is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                        recordOutcomeFailure("list_commands", debug, commandsOutcome)
                        emptyList()
                    }
                }
            }
        }
        val folder = loaded.mission?.let { it.workingDirectory?.value ?: loaded.cwd?.value }
        missionFolder = folder
        if (folder != null) launch { checkFolder(stretch, folder) }
        var mcp: SessionEvent.McpStatusChanged? = null
        var missionSettings: MissionSettings? = null
        while (!handleBeforeLoad(events.next(), stopAt = marked.requestId, onMcp = { mcp = it }, onMissionSettings = { missionSettings = it })) {}
        ownSends.keys.removeAll(settled)
        if (!fresh.working && handoffBeforeLoad != null) specHandoffs.forget(key, handoffBeforeLoad)
        mcp?.let { status -> session.update { reduce(it, status, thinkingClock()) } }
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
        while (true) handleBeforeLoad(events.next(), onMcp = { status -> session.update { reduce(it, status, thinkingClock()) } })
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
            specHandoffs.report(machineKey, decision.event)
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
        is SessionEvent.SpecHandoffSessionCreated -> specHandoffs.report(machineKey, event)
        is SessionEvent.ResponseMark -> {
            interrupts -= event.requestId
        }
        is SessionEvent.QueuedMessagesDiscarded -> applyQueuedDiscard(event)
        is SessionEvent.QueuedMessageHandedBack -> applyQueuedHandBack(event)
        is SessionEvent.AgentTurnCompleted -> {
            specHandoffs.ended(key)
            session.update { reduce(it, event, thinkingClock()) }
        }
        is SessionEvent.CreateMessage -> {
            event.message.string("id")?.let { id -> ownSends.values.removeIf { it.messageId == id } }
            session.update { reduce(it, event, thinkingClock()) }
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
        -> session.update { reduce(it, event, thinkingClock()) }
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

    private suspend fun olderPlan(stretch: ReadyStretch, loaded: List<JsonObject>): List<PlanStep>? {
        var cursor = loaded.firstOrNull()?.string("id") ?: return null
        val (errors, successes) = loaded.flatMap(::toolResults).partition { it.third }
        val failed = errors.mapTo(mutableSetOf()) { it.first }
        val succeeded = successes.mapTo(mutableSetOf()) { it.first }
        repeat(OLDER_PLAN_PAGES) {
            val page = stretch.call(DaemonMethods.GetSessionMessages, GetSessionMessagesParams(sessionId, limit = OLDER_PLAN_PAGE, cursor = cursor))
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
        if (!load.dropped) missionSettingsLost(connection, key).value = null
        return values
    }

    private var owed: MissionSettings?
        get() = owedMissionSettings(connections, key)
        set(value) {
            oweMissionSettings(connections, key, value)
        }

    /**
     * Tries [values] [PUT_BACK_TRIES] times. One the connection cut off stays [owed] for the next
     * load; one refused while the connection stays up is given up, so the sheet shows the defaults.
     */
    private suspend fun putBackSettings(stretch: ReadyStretch, values: MissionSettings) {
        var failure: Exception? = null
        repeat(PUT_BACK_TRIES) { attempt ->
            if (attempt > 0) delay(putBackRetry)
            try {
                stretch.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(sessionId, missionSettings = values))
                owed = null
                missionSettingsLost(stretch.connection, key).value = null
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "mission settings put back failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                failure = e
            }
        }
        if (!stretch.isActive) return
        owed = null
        missionSettingsLost(stretch.connection, key).value = MissionSettingsLoss(describe(checkNotNull(failure)))
    }

    // Last in the class: a load on another thread can answer before the constructor returns, and every field it touches must be set by then.
    init {
        scope.launch {
            // Each reconnect produces a new ReadyStretch in the map, even if the offline state was conflated.
            val shown = connections.map { it[machineKey] }.distinctUntilChanged()
            shown.mapNotNull { it?.connection }.distinctUntilChanged().collectLatest { connection ->
                coroutineScope {
                    interrupts.clear()
                    // Kept across drops, so a drain one attachment did not get to reaches the next. Subscribed before any
                    // load_session goes out, so no event after its answer is lost.
                    val events = SessionEvents()
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        connection.events.collect { if (it.sessionId == sessionId) events.add(it) }
                    }
                    combine(shown, retries) { current, retry -> current?.takeIf { it.connection === connection }?.let { it to retry } }
                        .distinctUntilChanged()
                        .collectLatest { active ->
                            if (active == null || active.first.whileActive { attach(active.first, events) } == null) {
                                publishStatus(stretch = null, active = false, ChatStatus.Connecting)
                            }
                        }
                }
            }
        }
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

        private const val SIGNED_OUT_MESSAGE = "You are signed out."

        internal fun isUnreachableLoadError(e: Exception): Boolean = when {
            e is TimeoutCancellationException -> true
            e is FactoryRestException -> false
            e is IOException && e.message != SIGNED_OUT_MESSAGE -> true
            else -> false
        }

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

private class LoadOutcome(val dropped: Boolean, val echoed: MissionSettings?)

private fun recordOutcomeFailure(what: String, debug: DebugLog, outcome: RpcOutcome<Nothing>) {
    debug.record(
        Category.Sessions,
        "$what failed",
        data = buildJsonObject { put("message", outcome.describeFailure()) },
        error = outcome.causeOrNull(),
    )
}

private suspend fun listModels(stretch: ReadyStretch, debug: DebugLog): List<ModelInfo>? =
    when (val outcome = stretch.callOutcome(DaemonMethods.ListModels, ListModelsParams())) {
        is RpcOutcome.Ok -> outcome.value.models.filterNot { it.disabled }
        is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
            recordOutcomeFailure("list_models", debug, outcome)
            null
        }
    }

internal fun describe(e: Exception): String = when (e) {
    is DaemonError -> e.message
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

internal fun rewindPreview(text: String): String =
    text.replace(Regex("\\s+"), " ").trim().truncateCodePoints(REWIND_PREVIEW_LENGTH)

/** Identity of an unanswered send attempt, carried by its restored draft so an explicit resend dedups. */
data class RetryAttempt(val messageId: String, val fingerprint: String)

/** A draft returned to the composer, carrying its attachments and optional uncertain attempt identity. */
data class RestoredDraft(
    val text: String,
    val attachments: List<Attachment> = emptyList(),
    val skipped: Skipped? = null,
    val retry: RetryAttempt? = null,
)

internal sealed interface SendOutcome {
    data object Delivered : SendOutcome

    data class Refused(val reason: String) : SendOutcome

    /** No answer came, so the daemon may have the message. */
    data class Unanswered(val reason: String, val retry: RetryAttempt) : SendOutcome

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

    data class Keep(val at: Long, val machineId: MachineId, val modelId: String, val acknowledgedAt: Long? = null)

    /**
     * Every mark comes from one clock, so a read sent after a keep was acknowledged lists it, and
     * whatever was marked before [clearedAt] belongs to a user who signed out.
     */
    data class State(val reads: Map<MachineId, Read> = emptyMap(), val keeps: List<Keep> = emptyList(), val clearedAt: Long = 0) {
        private val byMachine: Map<MachineId, List<String>> = (reads.keys + keeps.map { it.machineId }).associateWith { machineId ->
            val read = reads[machineId]
            val unseen = keeps.filter { it.machineId == machineId && (it.acknowledgedAt ?: Long.MAX_VALUE) > (read?.since ?: 0) }
            (read?.ids.orEmpty() + unseen.map { it.modelId }).distinct()
        }

        operator fun get(machineId: MachineId): List<String> = byMachine[machineId].orEmpty()

        fun read(machineId: MachineId, ids: List<String>, since: Long): State =
            if (since < clearedAt || since < (reads[machineId]?.since ?: 0)) this else copy(reads = reads + (machineId to Read(ids, since)))

        fun kept(at: Long, machineId: MachineId, modelId: String): State =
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

    fun loaded(machineId: MachineId, ids: List<String>, since: Long) = state.update { it.read(machineId, ids, since) }

    suspend fun load(machineId: MachineId, stretch: ReadyStretch) {
        val since = mark()
        val settings = when (val outcome = stretch.callOutcome(DaemonMethods.GetDefaultSettings, NoParams)) {
            is RpcOutcome.Ok -> outcome.value
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                recordOutcomeFailure("get_default_settings", debug, outcome)
                return
            }
        }
        loaded(machineId, settings.legacyModelOverrides, since)
    }

    fun keep(machineId: MachineId, stretch: ReadyStretch, modelId: String) {
        val at = mark()
        if (state.updateAndGet { it.kept(at, machineId, modelId) }.keeps.none { it.at == at }) return
        scope.launch {
            val ok = when (
                val outcome = stretch.callOutcome(
                    DaemonMethods.UpdateSessionDefaults,
                    UpdateSessionDefaultsParams(acknowledgeLegacyModelId = modelId),
                )
            ) {
                is RpcOutcome.Ok -> true
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    recordOutcomeFailure("update_session_defaults", debug, outcome)
                    false
                }
            }
            val answeredAt = mark()
            state.update { it.answered(at, answeredAt.takeIf { ok }) }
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


/**
 * A session the daemon made for a spec approved in a new chat. [firstMessage] is the prompt the
 * phone sends to start it, or null when another client asked for it and starts it.
 */
data class SpecHandoff(val sessionId: String, val firstMessage: String?)

/**
 * The spec handoffs this phone asked for, by machine and old session, until the daemon names the new
 * session. [start] gets each one as it lands, and [created] tells the old chat, if it is still open.
 */
class SpecHandoffs(private val lock: Any = Any(), private val start: (machineId: MachineId, SpecHandoff) -> Unit = { _, _ -> }) {
    private val _pending = MutableStateFlow<Map<SessionKey, String>>(emptyMap())

    /** The `specHandoffId` sent per source session. */
    val pending: StateFlow<Map<SessionKey, String>> = _pending.asStateFlow()

    private val _created = MutableSharedFlow<Pair<SessionKey, SpecHandoff>>(extraBufferCapacity = 64)

    /** Each handoff paired with its source session. */
    val created: SharedFlow<Pair<SessionKey, SpecHandoff>> = _created.asSharedFlow()

    /** A fresh `specHandoffId` for an answer from [key] that asks for a new session. */
    fun ask(key: SessionKey): String =
        UUID.randomUUID().toString().also { id -> _pending.update { it + (key to id) } }

    fun clear() = _pending.update { emptyMap() }

    fun forget(key: SessionKey, handoffId: String) =
        _pending.update { if (it[key] == handoffId) it - key else it }

    /** [key]'s turn ended, and the daemon names the new session before that, so no handoff is coming, as desktop decides. */
    fun ended(key: SessionKey) = _pending.update { it - key }

    /**
     * The daemon made the new session. Desktop starts it only when the id is the one it sent, and
     * otherwise just opens it; a handoff this phone did not ask for is left to the client that did.
     * The old chat and [ChatSessions] both report the notification, and only the first report counts.
     * Taking the handoff and starting it hold [lock], so a [clear] under it finds either no handoff or its started chat.
     */
    fun report(machineId: MachineId, event: SessionEvent.SpecHandoffSessionCreated) {
        val from = SessionKey(machineId, event.sessionId)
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
sealed interface SessionActionError {
    val id: Long

    data class Offline(override val id: Long) : SessionActionError

    data class UnsavedEdits(override val id: Long) : SessionActionError

    data class Failed(override val id: Long, val message: String) : SessionActionError
}

/** One completed archive recorded by [ChatSessions], ordered by strictly increasing [id]. */
data class ArchiveEvent(val id: Long, val key: SessionKey)

internal class RenameSequencer {
    internal class Entry {
        val mutex = Mutex()
        var nextId = 0L
        var highestStartedId = 0L
        val activeTickets = mutableListOf<Long>()
    }

    private val lock = Any()
    private val entries = mutableMapOf<SessionKey, Entry>()

    fun nextTicket(key: SessionKey): Ticket = synchronized(lock) {
        val entry = entries.getOrPut(key) { Entry() }
        val id = ++entry.nextId
        entry.activeTickets += id
        Ticket(key, entry, id)
    }

    fun isCurrent(ticket: Ticket): Boolean = synchronized(lock) {
        entries[ticket.key] === ticket.entry &&
            ticket.id >= ticket.entry.highestStartedId &&
            ticket.entry.activeTickets.lastOrNull() == ticket.id
    }

    private fun claimStart(ticket: Ticket): Boolean = synchronized(lock) {
        if (entries[ticket.key] !== ticket.entry ||
            ticket.id < ticket.entry.highestStartedId ||
            ticket.entry.activeTickets.lastOrNull() != ticket.id
        ) {
            return false
        }
        ticket.entry.highestStartedId = ticket.id
        true
    }

    fun retire(ticket: Ticket) = synchronized(lock) {
        ticket.entry.activeTickets.remove(ticket.id)
        if (ticket.entry.activeTickets.isEmpty() && entries[ticket.key] === ticket.entry) {
            entries.remove(ticket.key)
        }
    }

    suspend fun <T> run(ticket: Ticket, onSuperseded: T, block: suspend (isCurrent: () -> Boolean) -> T): T {
        return try {
            ticket.entry.mutex.withLock {
                if (!claimStart(ticket)) return@withLock onSuperseded
                block { isCurrent(ticket) }
            }
        } finally {
            retire(ticket)
        }
    }

    fun clear() = synchronized(lock) { entries.clear() }

    internal fun trackedKeyCount(): Int = synchronized(lock) { entries.size }

    class Ticket internal constructor(
        internal val key: SessionKey,
        internal val entry: Entry,
        internal val id: Long,
    )
}

class ChatSessions(
    private val scope: CoroutineScope,
    private val connections: StateFlow<Map<MachineId, ReadyStretch>>,
    private val credentials: CredentialSource,
    private val broker: ApprovalsBroker,
    private val debug: DebugLog = DebugLog.None,
    private val onTurnStarted: () -> Unit = {},
    private val onLeftWorking: (SessionKey) -> Unit = {},
    private val onRenamed: (SessionKey, title: String) -> Unit = { _, _ -> },
    private val onArchived: (SessionKey, archivedAt: String) -> Unit = { _, _ -> },
    private val onForked: (SessionKey, title: String, cwd: String?) -> Unit = { _, _, _ -> },
    private val firstTurns: FirstTurnStorage = FirstTurnStorage.Memory(),
    private val firstTurnWait: Duration = FIRST_TURN_WAIT,
    private val reconcileRetry: Duration = RECONCILE_RETRY,
    private val accountId: String? = null,
    private val loadTimeout: Duration = ChatController.LOAD_TIMEOUT,
    private val replacementLookupTimeout: Duration = REPLACEMENT_LOOKUP_TIMEOUT,
    val archiveStreamEpoch: Long = UUID.randomUUID().mostSignificantBits.let { if (it == 0L) 1L else it },
) {
    private val open = mutableMapOf<SessionKey, ChatController>()

    private val shown = mutableMapOf<SessionKey, MutableSet<Int>>()

    /** How many app sends hold each chat open, so a screen that closes it meanwhile cannot cancel them. */
    private val holds = mutableMapOf<SessionKey, Int>()

    private var closed = false

    private val work = SupervisorJob(scope.coroutineContext[Job])
    private val workScope = CoroutineScope(scope.coroutineContext + work)

    private var allTurns: List<FirstTurn> = firstTurns.load().map { it.afterRestart() }
    private val reconciling = mutableMapOf<String, Job>()
    private val retryAttachments = mutableMapOf<String, List<Attachment>>()
    private val refusedDrafts = mutableMapOf<SessionKey, MutableList<RestoredDraft>>()
    private var flushJob: Job? = null
    private var storeDirty = false

    private val _turns = MutableStateFlow<List<FirstTurn>>(emptyList())

    /** Every first message New session sent that the daemon has not been seen to take, oldest first. */
    val turns: StateFlow<List<FirstTurn>> = _turns.asStateFlow()

    private val _created = MutableStateFlow<SessionKey?>(null)

    /** The session a start just made, until [acknowledge], for the app to open. */
    val created: StateFlow<SessionKey?> = _created.asStateFlow()

    private val _defaults = MutableStateFlow<Map<MachineId, SessionDefaults>>(emptyMap())
    val defaults: StateFlow<Map<MachineId, SessionDefaults>> = _defaults.asStateFlow()

    private val renameSequencer = RenameSequencer()
    private val archiving = mutableSetOf<SessionKey>()
    private var nextArchiveEventId = 0L
    private val _archiveEvents = MutableStateFlow<List<ArchiveEvent>>(emptyList())

    /** Recent completed archives with monotonic ids so each NavRouter reconciles every archive once. */
    val archiveEvents: StateFlow<List<ArchiveEvent>> = _archiveEvents.asStateFlow()

    private var nextActionErrorId = 0L
    private val _actionErrors = MutableStateFlow<List<SessionActionError>>(emptyList())

    /** Pending row-level action errors in FIFO order, removed only after the UI acknowledges each id. */
    val actionErrors: StateFlow<List<SessionActionError>> = _actionErrors.asStateFlow()

    val legacy = LegacyOverrides(scope, debug)

    /** Opened by [openInBackground] and not by the screen since, so [release] may close them. */
    private val background = mutableSetOf<SessionKey>()

    internal var onHandoffStartForTest: (() -> Unit)? = null

    internal fun hasHold(machineId: String, sessionId: String): Boolean =
        synchronized(open) { SessionKey(MachineId(machineId), sessionId) in holds }

    internal suspend fun awaitWorkIdle() {
        while (true) {
            val pending = work.children.toList()
            if (pending.isEmpty()) return
            pending.forEach { it.join() }
        }
    }

    // The app sends the first message, so it still goes when the old chat was left before the daemon answered.
    private val handoffs = SpecHandoffs(lock = open) { machineId, handoff ->
        onHandoffStartForTest?.invoke()
        handoff.firstMessage?.let { sendHandoffMessage(SessionKey(machineId, handoff.sessionId), it) }
    }

    private val listening = mutableMapOf<DaemonConnection, Job>()
    private val connectionsJob: Job

    init {
        connectionsJob = scope.launch {
            connections.collect {
                if (it.isEmpty()) {
                    _defaults.value = emptyMap()
                    legacy.clear()
                }
                listenForHandoffs(it)
            }
        }
        synchronized(open) {
            applyAccountLocked()
            reconcileUnknownLocked()
        }
    }

    /** Called only from the one collector of [connections]. A connection that stays keeps its listener. */
    private fun listenForHandoffs(byMachine: Map<MachineId, ReadyStretch>) {
        val machineOf = byMachine.entries.associate { (machineId, stretch) -> stretch.connection to machineId }
        val removed = synchronized(open) {
            if (closed) return
            val stale = (listening.keys - machineOf.keys).mapNotNull { listening.remove(it) }
            for ((connection, machineId) in machineOf) {
                listening.getOrPut(connection) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        connection.events.collect {
                            if (it is SessionEvent.SpecHandoffSessionCreated) handoffs.report(machineId, it)
                            if (it is SessionEvent.AgentTurnCompleted) handoffs.ended(SessionKey(machineId, it.sessionId))
                        }
                    }
                }
            }
            stale
        }
        removed.forEach(Job::cancel)
    }

    /** Closes all chats and clears memory; when [purge] is true, attempts best-effort disk erasure, else pauses turns for same-user re-sign-in. */
    fun close(purge: Boolean) {
        val (chats, listeners, toSave) = synchronized(open) {
            if (closed) return
            val toSave = if (purge) {
                allTurns = emptyList()
                storeDirty = false
                emptyList()
            } else {
                val paused = allTurns.map { it.afterRestart() }
                if (paused != allTurns || storeDirty) {
                    allTurns = paused
                    storeDirty = false
                    paused
                } else {
                    null
                }
            }
            closed = true
            _turns.value = emptyList()
            _defaults.value = emptyMap()
            legacy.clear()
            connectionsJob.cancel()
            work.cancel()
            flushJob?.cancel()
            flushJob = null
            val detachedListeners = listening.values.toList().also { listening.clear() }
            reconciling.clear()
            retryAttachments.clear()
            refusedDrafts.clear()
            handoffs.clear()
            background.clear()
            shown.clear()
            holds.clear()
            renameSequencer.clear()
            archiving.clear()
            _archiveEvents.value = emptyList()
            _actionErrors.value = emptyList()
            _created.value = null
            Triple(open.values.toList().also { open.clear() }, detachedListeners, toSave)
        }
        listeners.forEach(Job::cancel)
        chats.forEach(ChatController::close)
        if (toSave != null && !firstTurns.save(toSave)) {
            debug.record(Category.Sessions, if (purge) "first turns sign-out commit failed" else "first turns suspend save failed")
        }
    }

    /** Called under [open]. Keeps only turns tagged for [accountId] (legacy adoption runs at vault restore before opening). */
    private fun applyAccountLocked() {
        val normalized = if (accountId == null) allTurns else allTurns.filter { it.accountId == accountId }
        val changed = normalized != allTurns
        allTurns = normalized
        if (changed || normalized.any { it.phase is FirstTurnPhase.Unknown }) {
            if (firstTurns.save(normalized)) {
                storeDirty = false
            } else {
                storeDirty = true
                debug.record(Category.Sessions, "first turns account sync save failed")
                scheduleFlushLocked()
            }
        }
        _turns.value = visibleTurnsLocked()
    }

    private fun reconcileUnknownLocked() {
        _turns.value.forEach { turn ->
            val unknown = turn.phase as? FirstTurnPhase.Unknown ?: return@forEach
            if (unknown.error == null) startReconcileLocked(turn, unknown)
        }
    }

    private fun startReconcileLocked(turn: FirstTurn, unknown: FirstTurnPhase.Unknown) {
        if (closed || turn.attempt in reconciling) return
        reconcile(turn, unknown)?.let { reconciling[turn.attempt] = it }
    }

    /** Retries delivery verification for a timed-out unverified first turn against its existing session id without creating a new one. */
    fun retryUnknown(attempt: String): Boolean = synchronized(open) {
        if (closed) return false
        val turn = allTurns.firstOrNull { it.attempt == attempt } ?: return false
        val unknown = turn.phase as? FirstTurnPhase.Unknown ?: return false
        if (unknown.error == null) return false
        val cleared = unknown.copy(error = null)
        settleTurnLocked(attempt) { cleared }
        startReconcileLocked(turn.copy(phase = cleared), cleared)
        true
    }

    fun keepLegacy(machineId: MachineId, model: ModelInfo) {
        if (synchronized(open) { closed }) return
        connections.value[machineId]?.let { legacy.keep(machineId, it, model.id) }
    }

    /**
     * `daemon.get_default_settings` and `daemon.list_models`, fetched again on every call since they
     * can change between sheet opens. The cached ones stay in [defaults] until the answer replaces them.
     */
    fun loadDefaults(machineId: MachineId) {
        if (synchronized(open) { closed }) return
        val stretch = connections.value[machineId] ?: return
        workScope.launch {
            val since = legacy.mark()
            val settings = when (val outcome = stretch.callOutcome(DaemonMethods.GetDefaultSettings, NoParams)) {
                is RpcOutcome.Ok -> outcome.value
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    recordOutcomeFailure("get_default_settings", debug, outcome)
                    return@launch
                }
            }
            legacy.loaded(machineId, settings.legacyModelOverrides, since)
            val modelId = settings.modelId ?: return@launch
            val models = listModels(stretch, debug) ?: return@launch
            val start = SessionSettings(
                modelId = modelId,
                reasoningEffort = settings.reasoningEffort ?: models.firstOrNull { it.id == modelId }?.defaultReasoningEffort.orEmpty(),
                interactionMode = settings.interactionMode,
                autonomyLevel = settings.autonomyLevel,
                availableAutonomyLevels = settings.availableAutonomyLevels,
            )
            synchronized(open) {
                if (!closed) _defaults.update { it + (machineId to SessionDefaults(start, models)) }
            }
        }
    }

    fun open(machineId: String, sessionId: String, taskId: Int = 0): ChatController {
        val key = SessionKey(MachineId(machineId), sessionId)
        val task = taskId.coerceAtLeast(0)
        val (chat, held, refused) = synchronized(open) {
            if (closed) {
                return ChatController(machineId, sessionId, connections, credentials, broker, scope, debug, loadTimeout = loadTimeout).also { it.close() }
            }
            background -= key
            shown.getOrPut(key) { mutableSetOf() } += task
            val created = controller(key)
            val waiting = allTurns.waitingIn(machineId, sessionId)
            Triple(created, waiting?.let { retryAttachments.remove(it.attempt) }, refusedDrafts.remove(key))
        }
        held?.let(chat::restoreAttachments)
        refused?.forEach { restoreDraft(chat, it) }
        return chat
    }

    fun close(machineId: String, sessionId: String, taskId: Int = 0) {
        val key = SessionKey(MachineId(machineId), sessionId)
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
                removeOpenLocked(key)
            }
        }
        releaseOn?.releaseFiles(task)
        toClose?.let { closed(key, it) }
    }

    /** Closes every session entry owned by [taskId] and releases its per-task FilesControllers. */
    fun closeTask(taskId: Int) = dropTasks { it == taskId.coerceAtLeast(0) }

    /** Drops every task not in [liveTaskIds] from [shown] and releases its per-task FilesControllers. */
    fun retainTasks(liveTaskIds: Set<Int>) = dropTasks { it !in liveTaskIds }

    private fun dropTasks(drop: (Int) -> Boolean) {
        val toRelease = mutableListOf<Pair<ChatController, Int>>()
        val toClose = mutableListOf<Pair<SessionKey, ChatController>>()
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
                    removeOpenLocked(key)
                    toClose += key to chat
                }
            }
            for (chat in open.values) {
                for (task in chat.fileTaskIds()) {
                    if (drop(task)) toRelease += chat to task
                }
            }
        }
        for ((chat, task) in toRelease) chat.releaseFiles(task)
        for ((key, chat) in toClose) closed(key, chat)
    }

    private fun closed(key: SessionKey, chat: ChatController) {
        if (chat.state.value.working) onLeftWorking(key)
        chat.close()
    }

    private class HeldChat(val chat: ChatController, val hold: Hold)

    /** Called under the lock. Keeps the chat open until the returned [Hold] closes, whatever its screen does meanwhile. */
    private fun hold(key: SessionKey, shouldClose: () -> Boolean = { true }): HeldChat {
        holds[key] = (holds[key] ?: 0) + 1
        return HeldChat(controller(key), Hold.once { unhold(key, close = shouldClose()) })
    }

    private fun unhold(key: SessionKey, close: Boolean = true) {
        val chat = synchronized(open) {
            if (closed) return
            val left = (holds[key] ?: return) - 1
            if (left > 0) {
                holds[key] = left
                null
            } else {
                holds -= key
                if (close && key !in shown && key !in background) removeOpenLocked(key) else null
            }
        }
        chat?.let { closed(key, it) }
    }

    private fun sendHandoffMessage(key: SessionKey, text: String) {
        val closeOnRelease = AtomicBoolean(true)
        val held = synchronized(open) {
            if (closed) return
            hold(key) { closeOnRelease.get() }
        }
        held.chat.sendWhenReady(text, held.hold) { delivered -> closeOnRelease.set(delivered) }
    }

    /** Closes the chat a rewind came [from] and opens the session it made with the message in its composer. */
    fun rewound(machineId: String, from: String, rewound: Rewound, taskId: Int = 0) {
        close(machineId, from, taskId)
        open(machineId, rewound.sessionId, taskId).prefill(rewound.text)
    }

    /** A chat the screen does not show, loaded so the daemon re-sends the session's pending request. */
    fun openInBackground(machineId: String, sessionId: String): ChatController = synchronized(open) {
        if (closed) {
            return@synchronized ChatController(machineId, sessionId, connections, credentials, broker, scope, debug, loadTimeout = loadTimeout).also { it.close() }
        }
        val key = SessionKey(MachineId(machineId), sessionId)
        if (key !in open) background += key
        controller(key)
    }

    /** Closes a chat [openInBackground] opened, unless the screen opened it since or an app send holds it. */
    fun release(machineId: String, sessionId: String) = synchronized(open) {
        val key = SessionKey(MachineId(machineId), sessionId)
        if (background.remove(key) && key !in holds) removeOpenLocked(key) else null
    }?.close()

    private fun removeOpenLocked(key: SessionKey): ChatController? {
        val chat = open.remove(key) ?: return null
        val waiting = chat.drainRestoredDrafts()
        if (waiting.isNotEmpty()) refusedDrafts.getOrPut(key) { mutableListOf() }.addAll(0, waiting)
        return chat
    }

    private fun controller(key: SessionKey) =
        open.getOrPut(key) {
            ChatController(
                key.machineId.value,
                key.sessionId,
                connections,
                credentials,
                broker,
                scope,
                debug,
                legacy = legacy,
                onTurnStarted = onTurnStarted,
                specHandoffs = handoffs,
                onRenamed = { onRenamed(key, it) },
                onArchived = { archivedAt ->
                    synchronized(open) { refusedDrafts.remove(key) }
                    onArchived(key, archivedAt)
                },
                onForked = { id, title, cwd -> onForked(SessionKey(key.machineId, id), title, cwd) },
                firstTurns = _turns,
                onRetryFirstTurn = { attempt, text, attachments -> retryFirstTurn(key, attempt, text, attachments) },
                onRetryUnknownFirstTurn = ::retryUnknown,
                onDiscardFirstTurn = ::discardTurn,
                onSendReplacement = { text, attachments, skipped, retry -> sendReplacement(key, text, attachments, skipped, retry) },
                loadTimeout = loadTimeout,
                renameSequencer = renameSequencer,
                onArchiveRequest = { taskId -> archiveSession(key, reportFailureInChat = true, initiatingTaskId = taskId) },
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
        if (closed) return@synchronized false
        if (retiringAttempt != null && allTurns.none { it.attempt == retiringAttempt && it.phase is FirstTurnPhase.Failed }) {
            return@synchronized true
        }
        val folder = cwd.trim()
        val sessionId = UUID.randomUUID().toString()
        val phase = if (folder.isEmpty()) FirstTurnPhase.Failed("Choose a folder for the session.") else FirstTurnPhase.Creating(sessionId)
        val turn = FirstTurn(UUID.randomUUID().toString(), firstMessage, machineId, folder, settings, phase, accountId = accountId)
        val next = allTurns.filterNot { it.attempt == retiringAttempt } + turn
        if (!persistStrictLocked(next)) return@synchronized false
        if (phase is FirstTurnPhase.Creating) launchWork { start(turn, sessionId) }
        true
    }

    /** Explicitly discards a single saved first turn by [attempt] id. Returns false when disk commit fails. */
    fun discardTurn(attempt: String): Boolean = synchronized(open) {
        if (closed) return@synchronized false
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

    fun acknowledgeActionError(id: Long): Boolean = synchronized(open) {
        val current = _actionErrors.value
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) {
            false
        } else {
            _actionErrors.value = next
            true
        }
    }

    private fun emitActionError(build: (Long) -> SessionActionError) {
        synchronized(open) {
            if (closed) return
            _actionErrors.value = _actionErrors.value + build(++nextActionErrorId)
        }
    }

    /**
     * Consults an already-loaded session's unsaved-file leave guard for [taskId] without loading the session.
     * Returns true when archiving may proceed now, or false once the Files leave prompt holds [SessionExit.Archive].
     */
    fun requestArchiveLeave(key: SessionKey, taskId: Int = 0): Boolean {
        val chat = synchronized(open) { if (closed) null else open[key] } ?: return true
        return chat.requestArchiveLeave(taskId)
    }

    /** True when any open Files tab for [key] (optionally excluding [excludingTaskId]) has an unsaved edit. */
    fun hasUnsavedFileEdits(key: SessionKey, excludingTaskId: Int? = null): Boolean {
        val chat = synchronized(open) { if (closed) null else open[key] } ?: return false
        return chat.hasUnsavedFileEdits(excludingTaskId)
    }

    /**
     * Renames [key] via `daemon.rename_session` without loading the session, serialized per session key,
     * syncing any open [ChatController] and reporting unsuperseded failures through [actionErrors].
     */
    fun renameSession(key: SessionKey, title: String) {
        val ticket = synchronized(open) {
            if (closed) return
            renameSequencer.nextTicket(key)
        }
        val job = launchWork {
            renameSequencer.run(ticket, Unit) { isCurrent ->
                val stretch = connections.value[key.machineId]
                if (stretch == null) {
                    if (isCurrent()) emitActionError { SessionActionError.Offline(it) }
                    return@run
                }
                when (val outcome = stretch.callOutcome(DaemonMethods.RenameSession, RenameSessionParams(key.sessionId, title))) {
                    is RpcOutcome.Ok -> if (outcome.value.success) {
                        val chat = synchronized(open) { if (closed) return@run else open[key] }
                        chat?.markRenamed(title)
                        onRenamed(key, title)
                    } else if (isCurrent()) {
                        emitActionError { SessionActionError.Failed(it, ChatController.FAILED_TO_RENAME) }
                    }
                    is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                        if (isCurrent()) {
                            emitActionError { SessionActionError.Failed(it, outcome.describeFailure()) }
                        }
                }
            }
        }
        if (job == null) {
            renameSequencer.retire(ticket)
        } else {
            job.invokeOnCompletion { renameSequencer.retire(ticket) }
        }
    }

    /**
     * Archives [key] via `daemon.archive_session` on the account scope without loading the session,
     * blocking when any open Files tab holds unsaved edits, clearing drafts, appending to [archiveEvents],
     * and reporting failures through [actionErrors].
     */
    fun archiveSession(key: SessionKey, initiatingTaskId: Int? = null): Boolean =
        archiveSession(key, reportFailureInChat = false, initiatingTaskId = initiatingTaskId)

    private fun archiveSession(
        key: SessionKey,
        reportFailureInChat: Boolean,
        initiatingTaskId: Int?,
    ): Boolean {
        val blocked = synchronized(open) {
            if (closed) return false
            if (open[key]?.hasUnsavedFileEdits() == true) {
                true
            } else {
                if (!archiving.add(key)) return false
                false
            }
        }
        if (blocked) {
            emitActionError { SessionActionError.UnsavedEdits(it) }
            return false
        }
        val job = launchWork {
            try {
                val stretch = connections.value[key.machineId]
                if (stretch == null) {
                    emitActionError { SessionActionError.Offline(it) }
                    return@launchWork
                }
                when (val outcome = stretch.callOutcome(DaemonMethods.ArchiveSession, ArchiveSessionParams(key.sessionId))) {
                    is RpcOutcome.Ok -> if (outcome.value.success) {
                        val chat = synchronized(open) {
                            if (closed) return@launchWork
                            refusedDrafts.remove(key)
                            open[key]
                        }
                        chat?.markArchived(notify = false)
                        onArchived(key, outcome.value.archivedAt)
                        synchronized(open) {
                            if (closed) return@launchWork
                            val event = ArchiveEvent(++nextArchiveEventId, key)
                            _archiveEvents.value = (_archiveEvents.value + event).takeLast(MAX_ARCHIVE_EVENTS)
                        }
                        chat?.notifyArchived()
                    } else {
                        reportArchiveFailure(key, ChatController.FAILED_TO_ARCHIVE, reportFailureInChat, initiatingTaskId)
                    }
                    is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                        reportArchiveFailure(key, outcome.describeFailure(), reportFailureInChat, initiatingTaskId)
                }
            } finally {
                synchronized(open) { archiving -= key }
            }
        }
        if (job == null) {
            synchronized(open) { archiving -= key }
            return false
        }
        return true
    }

    private fun reportArchiveFailure(
        key: SessionKey,
        message: String,
        reportFailureInChat: Boolean,
        initiatingTaskId: Int?,
    ) {
        val chat = synchronized(open) { if (closed) return else open[key] }
        if (reportFailureInChat && chat != null) {
            chat.recordArchiveFailure(message)
            val visibleToInitiator = initiatingTaskId?.let(chat::isVisibleIn) ?: chat.isVisible
            if (!visibleToInitiator) {
                emitActionError { SessionActionError.Failed(it, message) }
            }
        } else {
            emitActionError { SessionActionError.Failed(it, message) }
        }
    }

    private fun launchWork(block: suspend CoroutineScope.() -> Unit): Job? =
        synchronized(open) { if (!closed) workScope.launch(block = block) else null }

    private fun launchHeldWork(hold: Hold, block: suspend CoroutineScope.() -> Unit): Job? {
        if (synchronized(open) { closed }) {
            hold.close()
            return null
        }
        return workScope.launchHeld(hold, block = block)
    }

    private fun retryFirstTurn(
        key: SessionKey,
        attempt: String,
        text: String,
        attachments: List<Attachment>,
    ): RetryStart {
        val (held, updated, previous) = synchronized(open) {
            if (closed) return RetryStart.NotReady
            val existing = allTurns.firstOrNull {
                it.attempt == attempt && it.machineId == key.machineId.value && (it.phase as? FirstTurnPhase.Refused)?.sessionId == key.sessionId
            } ?: return RetryStart.NotReady
            val delivering = existing.copy(text = text, phase = FirstTurnPhase.Delivering(key.sessionId))
            val next = allTurns.map { if (it.attempt == attempt) delivering else it }
            if (!persistStrictLocked(next)) return RetryStart.SaveFailed
            if (attachments.isNotEmpty()) retryAttachments[attempt] = attachments
            RetryContext(hold(key), delivering, existing)
        }
        val deferred = try {
            held.chat.postDurable(
                text,
                attachments,
                messageId = attempt,
                beforeSend = { synchronized(open) { !closed && allTurns.any { it.attempt == attempt } } },
            )
        } catch (t: Throwable) {
            held.hold.close()
            throw t
        }
        if (deferred == null) {
            try {
                synchronized(open) {
                    if (!closed) {
                        retryAttachments.remove(attempt)
                        val rolledBack = allTurns.map { if (it.attempt == attempt) previous else it }
                        settleLocked(rolledBack)
                    }
                }
            } finally {
                held.hold.close()
            }
            return RetryStart.NotReady
        }
        launchHeldWork(held.hold) {
            val outcome = deferred.await()
            finishDelivery(updated, key.sessionId, outcome)
        }
        return RetryStart.Started
    }

    private suspend fun start(turn: FirstTurn, asked: String) {
        val machineKey = MachineId(turn.machineId)
        val initial = connections.value[machineKey]
        if (initial == null) {
            settleTurn(turn.attempt) { FirstTurnPhase.Failed("The machine is not connected.") }
            return
        }
        val credential = when (val credOutcome = runRpcOutcome { credentials.freshCredential(forceRefresh = false) }) {
            is RpcOutcome.Ok -> credOutcome.value ?: run {
                settleTurn(turn.attempt) { FirstTurnPhase.Failed("You are signed out.") }
                return
            }
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                recordOutcomeFailure("initialize_session", debug, credOutcome)
                settleTurn(turn.attempt) { FirstTurnPhase.Failed(credOutcome.describeFailure()) }
                return
            }
        }
        val stretch = connections.value[machineKey]?.takeIf(ReadyStretch::isActive)
            ?: initial.connection.readyStretch.value?.takeIf(ReadyStretch::isActive)
        if (stretch == null) {
            settleTurn(turn.attempt) { FirstTurnPhase.Failed("The machine is not connected.") }
            return
        }
        fun settleUnknown() {
            val unknown = FirstTurnPhase.Unknown(asked, created = false, resume = true)
            synchronized(open) {
                if (closed || allTurns.none { it.attempt == turn.attempt }) return
                settleTurnLocked(turn.attempt) { unknown }
                startReconcileLocked(turn.copy(phase = unknown), unknown)
            }
        }
        val made = when (val initOutcome = runRpcOutcome { initialize(stretch, credential.bearer, turn.cwd, turn.settings, asked) }) {
            is RpcOutcome.Ok -> initOutcome.value
            is RpcOutcome.NotFound -> {
                recordOutcomeFailure("initialize_session", debug, initOutcome)
                val missingFolder = initOutcome.kind == NotFoundKind.Directory
                val reason = if (missingFolder) missingFolderMessage(turn.cwd) else initOutcome.describeFailure()
                settleTurn(turn.attempt) { FirstTurnPhase.Failed(reason, missingFolder = missingFolder) }
                return
            }
            is RpcOutcome.AuthRejected -> {
                recordOutcomeFailure("initialize_session", debug, initOutcome)
                settleTurn(turn.attempt) { FirstTurnPhase.Failed(initOutcome.describeFailure()) }
                return
            }
            is RpcOutcome.Refused -> {
                recordOutcomeFailure("initialize_session", debug, initOutcome)
                if (initOutcome.code != null) settleTurn(turn.attempt) { FirstTurnPhase.Failed(initOutcome.describeFailure()) } else settleUnknown()
                return
            }
            is RpcOutcome.Transient -> {
                recordOutcomeFailure("initialize_session", debug, initOutcome)
                if (initOutcome.cause is NotConnectedException) settleTurn(turn.attempt) { FirstTurnPhase.Failed(initOutcome.describeFailure()) } else settleUnknown()
                return
            }
        }
        openAndHold(turn, made)?.let { deliverHeld(turn, made, it) }
    }

    private fun openAndHold(
        turn: FirstTurn,
        sessionId: String,
        stillEligible: (FirstTurn) -> Boolean = { true },
        releaseReconciling: Boolean = false,
    ): ChatController? = synchronized(open) {
        if (closed || allTurns.none { it.attempt == turn.attempt && stillEligible(it) }) return null
        settleTurnLocked(turn.attempt) { FirstTurnPhase.Created(sessionId) }
        if (releaseReconciling) reconciling.remove(turn.attempt)
        val key = SessionKey(MachineId(turn.machineId), sessionId)
        _created.value = key
        holds[key] = (holds[key] ?: 0) + 1
        controller(key)
    }

    private suspend fun deliverHeld(turn: FirstTurn, sessionId: String, chat: ChatController) {
        val key = SessionKey(MachineId(turn.machineId), sessionId)
        try {
            val outcome = chat.deliverFirst(
                text = turn.text,
                messageId = turn.attempt,
                wait = firstTurnWait,
                onSending = {
                    synchronized(open) {
                        if (closed || allTurns.none { it.attempt == turn.attempt }) return@deliverFirst DeliverGate.Cancelled
                        if (updateTurnStrictLocked(turn.attempt) { FirstTurnPhase.Delivering(sessionId) }) DeliverGate.Proceed else DeliverGate.SaveFailed
                    }
                },
                beforeSend = { synchronized(open) { !closed && allTurns.any { it.attempt == turn.attempt } } },
            )
            finishDelivery(turn, sessionId, outcome)
        } finally {
            unhold(key)
        }
    }

    private fun finishDelivery(turn: FirstTurn, sessionId: String, outcome: SendOutcome) {
        when (outcome) {
            SendOutcome.Delivered -> synchronized(open) {
                if (closed) return
                retryAttachments.remove(turn.attempt)
                settleTurnLocked(turn.attempt) { null }
            }
            is SendOutcome.Refused -> synchronized(open) {
                if (closed) return
                settleTurnLocked(turn.attempt) { FirstTurnPhase.Refused(sessionId, outcome.reason) }
                giveBackAttachmentsLocked(turn.attempt, SessionKey(MachineId(turn.machineId), sessionId))
            }
            is SendOutcome.Unanswered -> {
                val unknown = FirstTurnPhase.Unknown(sessionId, created = true)
                synchronized(open) {
                    if (closed) return
                    settleTurnLocked(turn.attempt) { unknown }
                    startReconcileLocked(turn.copy(phase = unknown), unknown)
                }
            }
            SendOutcome.Cancelled -> Unit
        }
    }

    private fun sendReplacement(
        key: SessionKey,
        text: String,
        attachments: List<Attachment>,
        skipped: Skipped?,
        retry: RetryAttempt? = null,
    ): Boolean {
        val held = synchronized(open) {
            if (closed) return false
            hold(key)
        }
        val deferred = try {
            held.chat.postOrdinary(
                text,
                attachments,
                retry = retry,
                beforeSend = { synchronized(open) { !closed } },
            )
        } catch (t: Throwable) {
            held.hold.close()
            throw t
        }
        if (deferred == null) {
            held.hold.close()
            return false
        }
        val draft = RestoredDraft(text, attachments, skipped)
        launchHeldWork(held.hold) {
            when (val outcome = deferred.await()) {
                SendOutcome.Delivered, SendOutcome.Cancelled -> Unit
                is SendOutcome.Refused -> restoreReplacement(key, draft)
                is SendOutcome.Unanswered -> {
                    val stillActive = { synchronized(open) { !closed } }
                    launchWork {
                        val poll = withTimeoutOrNull(replacementLookupTimeout) {
                            pollDelivery(key, outcome.retry.messageId, keepChecking = stillActive)
                        } ?: if (stillActive()) PollOutcome.TimedOut else PollOutcome.Stopped
                        when (poll) {
                            PollOutcome.Stopped -> Unit
                            PollOutcome.TimedOut -> if (stillActive()) {
                                restoreReplacement(key, draft.copy(retry = outcome.retry))
                            }
                            is PollOutcome.Checked -> when (poll.check) {
                                DeliveryCheck.Delivered -> Unit
                                DeliveryCheck.Unverified -> if (stillActive()) {
                                    restoreReplacement(key, draft.copy(retry = outcome.retry))
                                }
                                DeliveryCheck.NotFound, DeliveryCheck.SessionGone -> if (stillActive()) {
                                    restoreReplacement(key, draft)
                                }
                            }
                        }
                    }
                }
            }
        }
        return true
    }

    private fun restoreReplacement(key: SessionKey, draft: RestoredDraft) = synchronized(open) {
        if (closed) return@synchronized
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
        data class Checked(val check: DeliveryCheck) : PollOutcome
        data object TimedOut : PollOutcome
        data object Stopped : PollOutcome
    }

    private suspend fun awaitReadyStretch(machineId: MachineId): ReadyStretch =
        connections.mapNotNull { it[machineId]?.takeIf(ReadyStretch::isActive) }.first()

    private suspend fun checkDelivered(
        stretch: ReadyStretch,
        sessionId: String,
        bearer: String,
        messageId: String,
    ): DeliveryCheck {
        val loaded = stretch.call(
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
                stretch.call(DaemonMethods.GetSessionMessages, GetSessionMessagesParams(sessionId, limit = RECONCILE_PAGE, cursor = cursor))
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
        key: SessionKey,
        messageId: String,
        connectedTimeout: Duration? = null,
        keepChecking: () -> Boolean,
    ): PollOutcome {
        var forceRefresh = false
        var remaining = connectedTimeout
        suspend fun pollOnStretch(stretch: ReadyStretch): PollOutcome {
            while (true) {
                if (!keepChecking()) return PollOutcome.Stopped
                val credential = credentials.freshCredential(forceRefresh = forceRefresh)
                if (credential == null) {
                    delay(reconcileRetry)
                    continue
                }
                forceRefresh = false
                when (val pollOutcome = runRpcOutcome { checkDelivered(stretch, key.sessionId, credential.bearer, messageId) }) {
                    is RpcOutcome.Ok -> return PollOutcome.Checked(pollOutcome.value)
                    is RpcOutcome.NotFound -> {
                        if (pollOutcome.kind == NotFoundKind.Entity) return PollOutcome.Checked(DeliveryCheck.SessionGone)
                        debug.record(Category.Sessions, "first message check daemon error", data = buildJsonObject { put("message", pollOutcome.describeFailure()) })
                        delay(reconcileRetry)
                    }
                    is RpcOutcome.AuthRejected -> {
                        debug.record(Category.Sessions, "first message check auth failed", data = buildJsonObject { put("message", pollOutcome.describeFailure()) })
                        forceRefresh = true
                        delay(reconcileRetry)
                    }
                    is RpcOutcome.Refused -> {
                        debug.record(
                            Category.Sessions,
                            "first message check daemon error",
                            data = buildJsonObject {
                                pollOutcome.code?.let { put("code", it) }
                                put("message", pollOutcome.describeFailure())
                            },
                        )
                        delay(reconcileRetry)
                    }
                    is RpcOutcome.Transient -> {
                        debug.record(
                            Category.Sessions,
                            "first message check failed",
                            data = buildJsonObject { put("message", pollOutcome.describeFailure()) },
                            error = pollOutcome.cause,
                        )
                        delay(reconcileRetry)
                    }
                }
            }
        }
        while (true) {
            if (!keepChecking()) return PollOutcome.Stopped
            val stretch = awaitReadyStretch(key.machineId)
            if (!keepChecking()) return PollOutcome.Stopped
            val budget = remaining
            if (budget != null && budget <= Duration.ZERO) return PollOutcome.TimedOut
            val timer = budget?.let { stretch.startTimer() }
            val outcome = stretch.whileActive {
                if (budget == null) {
                    pollOnStretch(stretch)
                } else {
                    withTimeoutOrNull(budget) { pollOnStretch(stretch) } ?: PollOutcome.TimedOut
                }
            }
            if (outcome != null) return outcome
            if (budget != null && timer != null) {
                val next = budget - timer.elapsed()
                remaining = next
                if (next <= Duration.ZERO) return PollOutcome.TimedOut
            }
        }
    }

    /**
     * Asks [unknown]'s session whether the daemon has [turn]'s message once its machine connects.
     * Delivered only when the exact attempt id is found in the transcript, queue, or older history pages.
     * When [unknown.resume] is true (live `initialize_session` cutoff) and the session exists without the message,
     * opens that session and delivers once; otherwise never resends. Transient errors retry until the connected
     * [loadTimeout] budget expires and then settle Unknown with [START_CHECK_TIMEOUT] for explicit user retry;
     * a missing session returns the prompt to New session with its machine and folder.
     */
    private fun reconcile(turn: FirstTurn, unknown: FirstTurnPhase.Unknown) = launchWork {
        var resumed: ChatController? = null
        var ownsGuard = true
        try {
            val key = SessionKey(MachineId(turn.machineId), unknown.sessionId)
            when (
                val outcome = pollDelivery(
                    key,
                    turn.attempt,
                    connectedTimeout = loadTimeout,
                ) { stillUnknown(turn.attempt) }
            ) {
                PollOutcome.Stopped -> Unit
                PollOutcome.TimedOut -> synchronized(open) {
                    if (!closed && allTurns.any { it.attempt == turn.attempt && it.phase is FirstTurnPhase.Unknown }) {
                        settleTurnLocked(turn.attempt) { unknown.copy(error = START_CHECK_TIMEOUT) }
                        reconciling.remove(turn.attempt)
                        ownsGuard = false
                    }
                }
                is PollOutcome.Checked -> {
                    val check = outcome.check
                    if (check == DeliveryCheck.NotFound && unknown.resume) {
                        resumed = openAndHold(turn, unknown.sessionId, stillEligible = { it.phase is FirstTurnPhase.Unknown }, releaseReconciling = true)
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
                            if (!closed && allTurns.any { it.attempt == turn.attempt && it.phase is FirstTurnPhase.Unknown }) {
                                settleTurnLocked(turn.attempt) { next }
                                if (next is FirstTurnPhase.Refused) giveBackAttachmentsLocked(turn.attempt, SessionKey(MachineId(turn.machineId), next.sessionId)) else retryAttachments.remove(turn.attempt)
                                if (unknown.resume && (next == null || next is FirstTurnPhase.Refused)) _created.value = key
                            }
                        }
                    }
                }
            }
        } finally {
            if (ownsGuard) {
                synchronized(open) {
                    if (!closed && reconciling[turn.attempt] === coroutineContext[Job]) {
                        reconciling.remove(turn.attempt)
                    }
                }
            }
        }
        resumed?.let { deliverHeld(turn, unknown.sessionId, it) }
    }

    /**
     * Called under [open]. A refused retry's attachments go back only to its chat while a screen shows it, under the same lock
     * as [close], so a chat left before the refusal does not take them with it as it closes. Otherwise they wait for [open].
     */
    private fun giveBackAttachmentsLocked(attempt: String, key: SessionKey) {
        val chat = open[key]?.takeIf { key in shown } ?: return
        retryAttachments.remove(attempt)?.let(chat::restoreAttachments)
    }

    private fun stillUnknown(attempt: String): Boolean = synchronized(open) {
        !closed && allTurns.any { it.attempt == attempt && it.phase is FirstTurnPhase.Unknown }
    }

    private fun settleTurn(attempt: String, next: (FirstTurn) -> FirstTurnPhase?) = synchronized(open) {
        if (closed) return@synchronized
        settleTurnLocked(attempt, next)
    }

    private fun settleTurnLocked(attempt: String, next: (FirstTurn) -> FirstTurnPhase?) {
        if (allTurns.none { it.attempt == attempt }) return
        val updated = allTurns.mapNotNull { turn -> if (turn.attempt == attempt) next(turn)?.let { turn.copy(phase = it) } else turn }
        if (updated == allTurns) return
        settleLocked(updated)
    }

    private fun settleLocked(next: List<FirstTurn>) {
        allTurns = next
        if (firstTurns.save(next)) {
            storeDirty = false
            flushJob?.cancel()
            flushJob = null
        } else {
            storeDirty = true
            debug.record(Category.Sessions, "first turns save failed")
            scheduleFlushLocked()
        }
        if (!closed) _turns.value = visibleTurnsLocked()
    }

    private fun updateTurnStrictLocked(attempt: String, next: (FirstTurn) -> FirstTurnPhase?): Boolean {
        if (allTurns.none { it.attempt == attempt }) return false
        val updated = allTurns.mapNotNull { turn -> if (turn.attempt == attempt) next(turn)?.let { turn.copy(phase = it) } else turn }
        if (updated == allTurns) return true
        return persistStrictLocked(updated)
    }

    private fun persistStrictLocked(next: List<FirstTurn>): Boolean {
        if (!firstTurns.save(next)) {
            storeDirty = true
            debug.record(Category.Sessions, "first turns save failed")
            return false
        }
        storeDirty = false
        flushJob?.cancel()
        flushJob = null
        allTurns = next
        if (!closed) _turns.value = visibleTurnsLocked()
        return true
    }

    private fun scheduleFlushLocked() {
        if (closed || flushJob?.isActive == true) return
        flushJob = workScope.launch {
            var delayMs = minOf(PERSIST_RETRY_INITIAL_MS, reconcileRetry.inWholeMilliseconds.coerceAtLeast(1L))
            repeat(PERSIST_RETRY_ATTEMPTS) {
                delay(delayMs)
                val done = synchronized(open) {
                    if (closed) return@synchronized true
                    if (firstTurns.save(allTurns)) {
                        storeDirty = false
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
                if (!closed) flushJob = null
            }
        }
    }

    private fun visibleTurnsLocked(): List<FirstTurn> {
        val account = accountId ?: return allTurns
        return allTurns.filter { it.accountId == account }
    }

    private data class RetryContext(val held: HeldChat, val delivering: FirstTurn, val previous: FirstTurn)

    private suspend fun initialize(
        stretch: ReadyStretch,
        bearer: String,
        cwd: String,
        settings: SessionSettings?,
        sessionId: String,
    ): String {
        val started = System.nanoTime()
        val result = stretch.call(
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
        const val MAX_ARCHIVE_EVENTS = 64
        const val NOT_SENT = "The app closed before the message went out."
        const val NOT_STARTED = "The app closed before the session started."
        const val START_INTERRUPTED = "The connection was lost before the session started."
        const val START_CHECK_TIMEOUT = "The machine did not respond in time."
        const val NOT_VERIFIED = "Could not confirm whether this message was sent. Check the conversation before sending again."
        const val SESSION_GONE = "That session is no longer available on the machine."
        const val SAVE_FAILED = "Could not save the message on this phone."
    }
}

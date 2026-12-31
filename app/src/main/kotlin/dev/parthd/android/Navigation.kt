package dev.parthd.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ArchiveEvent
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import kotlin.math.abs
import kotlin.math.sign

internal sealed interface Screen {
    data object Settings : Screen
    data object SettingsGeneral : Screen
    data object SettingsAppearance : Screen
    data object Inbox : Screen
    data object AllSessions : Screen
    data object Automations : Screen
    data object Missions : Screen
    data class Mission(val open: OpenSession) : Screen
    data class Session(val open: OpenSession) : Screen

    /** A workstream by its orchestrator's id. [machineId] is the listed machine the orchestrator runs on, found when it opened. */
    data class Workstream(val id: String, val title: String, val machineId: MachineId?) : Screen
}

private fun Screen.sameAs(other: Screen): Boolean = when (this) {
    is Screen.Session -> other is Screen.Session && open.sameSession(other.open)
    is Screen.Mission -> other is Screen.Mission && open.sameSession(other.open)
    is Screen.Workstream -> other is Screen.Workstream && id == other.id
    else -> this == other
}

private fun Screen.routeKey(): String = when (this) {
    Screen.Settings -> "settings"
    Screen.SettingsGeneral -> "settings-general"
    Screen.SettingsAppearance -> "settings-appearance"
    Screen.Inbox -> "inbox"
    Screen.AllSessions -> "all-sessions"
    Screen.Automations -> "automations"
    Screen.Missions -> "missions"
    is Screen.Mission -> "mission:${open.machineId.value}:${open.sessionId}"
    is Screen.Session -> "session:${open.machineId.value}:${open.sessionId}"
    is Screen.Workstream -> "workstream:$id"
}

private fun OpenSession.sameSession(other: OpenSession) = machineId == other.machineId && sessionId == other.sessionId

private fun Screen.matchesSession(key: SessionKey): Boolean = when (this) {
    is Screen.Workstream -> id == key.sessionId && (machineId == null || machineId == key.machineId)
    else -> chat?.let { it.machineId == key.machineId && it.sessionId == key.sessionId } == true
}

/**
 * Read-only snapshot of the screens over the New session screen, bottom first. Empty is New session
 * alone. All transitions live inside [NavRouter] so no caller can mutate the stack without
 * consulting the active screen's [LeaveGuard].
 */
@Immutable
internal data class NavStack(val screens: List<Screen> = emptyList()) {
    val top: Screen? get() = screens.lastOrNull()

    /** The session on screen, a mission's included, which the sidebar marks as selected and which counts as read. */
    val session: OpenSession? get() = when (val top = top) {
        is Screen.Session -> top.open
        is Screen.Mission -> top.open
        else -> null
    }
}

private fun NavStack.fromHome(screen: Screen?): NavStack = when {
    screen == null -> NavStack()
    screens.size == 1 && screens[0].sameAs(screen) -> this
    else -> NavStack(listOf(screen))
}

private fun NavStack.push(screen: Screen): NavStack = NavStack(screens + screen)

private fun NavStack.pop(): NavStack = NavStack(screens.dropLast(1))

private fun NavStack.learned(screen: Screen): NavStack = NavStack(screens.map { if (it.sameAs(screen)) screen else it })

private fun NavStack.close(screen: Screen): NavStack = if (top?.sameAs(screen) == true) pop() else this

private fun NavStack.removeSession(key: SessionKey): NavStack {
    val kept = screens.filterNot { it.matchesSession(key) }
    return if (kept.size == screens.size) this else NavStack(kept)
}

private fun NavStack.showSession(open: OpenSession): NavStack {
    val top = top
    if (top is Screen.Session && top.open.sameSession(open)) return this
    return NavStack((if (top is Screen.Session) screens.dropLast(1) else screens) + Screen.Session(open))
}

private fun NavStack.landMission(created: OpenSession): NavStack {
    val missions = screens.indexOf(Screen.Missions)
    val under = if (missions >= 0) screens.take(missions + 1) else screens + Screen.Missions
    return NavStack(under + Screen.Mission(created))
}

private fun NavStack.closedBy(next: NavStack): List<Screen> = screens.filter { old -> next.screens.none { it.sameAs(old) } }

private fun NavStack.moveTo(next: NavStack, closeChat: (machineId: MachineId, sessionId: String) -> Unit, clearSearch: () -> Unit): NavStack {
    val kept = next.screens.mapNotNull { it.chat }.toSet()
    for (gone in closedBy(next)) {
        val chat = gone.chat
        if (chat != null && chat !in kept) closeChat(chat.machineId, chat.sessionId)
        if (gone == Screen.AllSessions) clearSearch()
    }
    return next
}

private val Screen.chat: OpenSession? get() = when (this) {
    is Screen.Session -> open.copy(title = "")
    is Screen.Mission -> open.copy(title = "")
    is Screen.Workstream -> machineId?.let { OpenSession(it, id, "") }
    else -> null
}

/**
 * Gate consulted by [NavRouter] before committing any transition that leaves the guarded screen.
 * Return true to proceed now, or false after presenting a confirmation prompt that will later call
 * [ScreenLeaveHost.proceed] or [ScreenLeaveHost.cancel].
 */
internal fun interface LeaveGuard {
    fun requestLeave(): Boolean
}

internal sealed interface PendingMove {
    data object Back : PendingMove
    data class Push(val screen: Screen) : PendingMove
    data class Close(val screen: Screen, val refreshSessions: Boolean = false) : PendingMove
    data class RemoveSession(val key: SessionKey, val refreshSessions: Boolean = false) : PendingMove
    data class FromHome(val screen: Screen?) : PendingMove
    data class ShowSession(val open: OpenSession) : PendingMove
    data class LandMission(val created: OpenSession, val closeOrigin: Screen? = null) : PendingMove
    data object LogOut : PendingMove
}

/**
 * Single choke point for all screen-stack transitions. Every transition that leaves the active
 * screen consults its registered [LeaveGuard] before mutating [stack] or running cleanup hooks.
 */
@Stable
internal class NavRouter(
    initial: NavStack = NavStack(),
    pending: PendingMove? = null,
    initialArchiveEventId: Long = 0L,
    initialArchiveEventEpoch: Long = 0L,
    private var closeChat: (machineId: MachineId, sessionId: String) -> Unit = { _, _ -> },
    private var clearSearch: () -> Unit = {},
    private var onLogOut: () -> Unit = {},
    private var onRefreshSessions: () -> Unit = {},
    private var onNavigate: () -> Unit = {},
) {
    var stack by mutableStateOf(initial)
        private set

    var pending by mutableStateOf(pending)
        private set

    var lastReconciledArchiveEpoch: Long = initialArchiveEventEpoch
        private set

    var lastReconciledArchiveId: Long = initialArchiveEventId.coerceAtLeast(0L)
        private set

    val top: Screen? get() = stack.top
    val session: OpenSession? get() = stack.session
    val screens: List<Screen> get() = stack.screens

    private val guards = mutableListOf<Pair<Screen, LeaveGuard>>()

    fun bind(
        closeChat: (machineId: MachineId, sessionId: String) -> Unit = this.closeChat,
        clearSearch: () -> Unit = this.clearSearch,
        onLogOut: () -> Unit = this.onLogOut,
        onRefreshSessions: () -> Unit = this.onRefreshSessions,
        onNavigate: () -> Unit = this.onNavigate,
    ) {
        this.closeChat = closeChat
        this.clearSearch = clearSearch
        this.onLogOut = onLogOut
        this.onRefreshSessions = onRefreshSessions
        this.onNavigate = onNavigate
    }

    fun registerLeaveGuard(screen: Screen, guard: LeaveGuard): () -> Unit {
        val entry = screen to guard
        guards += entry
        return { guards.remove(entry) }
    }

    fun requestFromHome(screen: Screen?, sidebar: SidebarState? = null): Boolean {
        sidebar?.closeDrawer()
        return request(PendingMove.FromHome(screen))
    }

    fun requestPush(screen: Screen): Boolean = request(PendingMove.Push(screen))

    fun requestBack(): Boolean = request(PendingMove.Back)

    fun requestClose(screen: Screen, refreshSessions: Boolean = false): Boolean =
        request(PendingMove.Close(screen, refreshSessions))

    fun requestRemoveSession(key: SessionKey, refreshSessions: Boolean = false): Boolean =
        request(PendingMove.RemoveSession(key, refreshSessions))

    fun reconcileArchiveEvents(epoch: Long, events: List<ArchiveEvent>) {
        if (lastReconciledArchiveEpoch != epoch) {
            lastReconciledArchiveEpoch = epoch
            lastReconciledArchiveId = 0L
        }
        val latest = events.lastOrNull()?.id ?: 0L
        if (lastReconciledArchiveId > latest) {
            lastReconciledArchiveId = 0L
        }
        for (event in events) {
            if (event.id <= lastReconciledArchiveId) continue
            requestRemoveSession(event.key, refreshSessions = false)
            lastReconciledArchiveId = event.id
        }
    }

    fun requestShowSession(open: OpenSession): Boolean =
        request(PendingMove.ShowSession(open))

    fun requestLandNewSession(created: OpenSession, startShown: Boolean = top == null, onListed: () -> Unit = {}): Boolean {
        if (!startShown) {
            onListed()
            return false
        }
        return requestShowSession(created)
    }

    fun requestLandMission(created: OpenSession, closeOrigin: Screen? = null): Boolean =
        request(PendingMove.LandMission(created, closeOrigin))

    fun requestLogOut(sidebar: SidebarState? = null): Boolean {
        sidebar?.closeDrawer()
        return request(PendingMove.LogOut)
    }

    fun learned(screen: Screen) {
        stack = stack.learned(screen)
    }

    fun proceedHeld(): Boolean {
        val move = pending ?: return false
        pending = null
        execute(move)
        return true
    }

    fun cancelHeld() {
        pending = null
    }

    private fun request(move: PendingMove): Boolean {
        val next = targetFor(move)
        if (next == stack && move !is PendingMove.LogOut) {
            if (move is PendingMove.Close && move.refreshSessions) onRefreshSessions()
            if (move is PendingMove.RemoveSession && move.refreshSessions) onRefreshSessions()
            return true
        }
        val blocking = stack.top?.takeIf { current -> next.top?.sameAs(current) != true }
        if (pending != null && blocking == null && move !is PendingMove.LogOut && move !is PendingMove.RemoveSession) return true
        val guard = blocking?.let { current -> guards.lastOrNull { it.first.sameAs(current) }?.second }
        if (guard != null && !guard.requestLeave()) {
            pending = move
            return false
        }
        if (blocking != null || move is PendingMove.LogOut) pending = null
        execute(move)
        return true
    }

    private fun execute(move: PendingMove) {
        val next = targetFor(move)
        when (move) {
            PendingMove.LogOut -> {
                onLogOut()
                commit(next, forceNotify = true)
            }
            is PendingMove.Close -> {
                commit(next)
                if (move.refreshSessions) onRefreshSessions()
            }
            is PendingMove.RemoveSession -> {
                commit(next)
                if (move.refreshSessions) onRefreshSessions()
            }
            else -> commit(next)
        }
    }

    private fun targetFor(move: PendingMove): NavStack = when (move) {
        PendingMove.Back -> stack.pop()
        is PendingMove.Push -> stack.push(move.screen)
        is PendingMove.Close -> stack.close(move.screen)
        is PendingMove.RemoveSession -> stack.removeSession(move.key)
        is PendingMove.FromHome -> stack.fromHome(move.screen)
        is PendingMove.ShowSession -> stack.showSession(move.open)
        is PendingMove.LandMission -> (if (move.closeOrigin != null) stack.close(move.closeOrigin) else stack).landMission(move.created)
        PendingMove.LogOut -> NavStack()
    }

    private fun commit(next: NavStack, forceNotify: Boolean = false) {
        val changed = next != stack
        stack = stack.moveTo(next, closeChat, clearSearch)
        if (changed || forceNotify) onNavigate()
    }

    companion object {
        val Saver = Saver<NavRouter, ArrayList<String>>(
            save = { router ->
                val out = ArrayList<String>()
                val screenTokens = router.stack.screens.flatMap(::savedScreen)
                out += router.lastReconciledArchiveEpoch.toString()
                out += router.lastReconciledArchiveId.toString()
                out += screenTokens.size.toString()
                out += screenTokens
                out += savedMove(router.pending)
                out
            },
            restore = { saved ->
                val lastArchiveEpoch = saved.getOrNull(0)?.toLongOrNull() ?: 0L
                val lastArchiveId = saved.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val count = saved.getOrNull(2)?.toIntOrNull()?.coerceIn(0, (saved.size - 3).coerceAtLeast(0)) ?: 0
                val screens = if (count > 0) restoredScreens(saved.subList(3, 3 + count)) else emptyList()
                val move = if (3 + count < saved.size) restoredMove(saved.subList(3 + count, saved.size)) else null
                NavRouter(
                    NavStack(screens),
                    move,
                    initialArchiveEventId = lastArchiveId,
                    initialArchiveEventEpoch = lastArchiveEpoch,
                )
            },
        )

        private fun savedScreen(screen: Screen): List<String> = when (screen) {
            Screen.Settings -> listOf(SETTINGS)
            Screen.SettingsGeneral -> listOf(SETTINGS_GENERAL)
            Screen.SettingsAppearance -> listOf(SETTINGS_APPEARANCE)
            Screen.Inbox -> listOf(INBOX)
            Screen.AllSessions -> listOf(ALL_SESSIONS)
            Screen.Automations -> listOf(AUTOMATIONS)
            Screen.Missions -> listOf(MISSIONS)
            is Screen.Mission -> listOf(MISSION, screen.open.machineId.value, screen.open.sessionId, screen.open.title)
            is Screen.Session -> listOf(SESSION, screen.open.machineId.value, screen.open.sessionId, screen.open.title)
            is Screen.Workstream -> listOf(WORKSTREAM, screen.id, screen.title, screen.machineId?.value.orEmpty())
        }

        private fun readOpenSession(saved: List<String>, at: Int): OpenSession? {
            if (at + 2 >= saved.size || saved[at].isBlank() || saved[at + 1].isBlank()) return null
            return OpenSession(MachineId(saved[at]), saved[at + 1], saved[at + 2])
        }

        private fun restoredScreens(saved: List<String>): List<Screen> {
            val screens = mutableListOf<Screen>()
            var at = 0
            while (at < saved.size) {
                val (screen, next) = readScreen(saved, at)
                if (screen != null) screens += screen
                at = next
            }
            return screens
        }

        private fun readScreen(saved: List<String>, at: Int): Pair<Screen?, Int> = when (saved[at]) {
            MISSION -> readOpenSession(saved, at + 1)?.let(Screen::Mission) to (at + 4)
            SESSION -> readOpenSession(saved, at + 1)?.let(Screen::Session) to (at + 4)
            WORKSTREAM -> Screen.Workstream(saved[at + 1], saved[at + 2], saved[at + 3].ifEmpty { null }?.let(::MachineId)) to (at + 4)
            SETTINGS -> Screen.Settings to (at + 1)
            SETTINGS_GENERAL -> Screen.SettingsGeneral to (at + 1)
            SETTINGS_APPEARANCE -> Screen.SettingsAppearance to (at + 1)
            INBOX -> Screen.Inbox to (at + 1)
            ALL_SESSIONS -> Screen.AllSessions to (at + 1)
            AUTOMATIONS -> Screen.Automations to (at + 1)
            else -> Screen.Missions to (at + 1)
        }

        private fun savedMove(move: PendingMove?): List<String> = when (move) {
            null -> emptyList()
            PendingMove.Back -> listOf(MOVE_BACK)
            is PendingMove.Push -> listOf(MOVE_PUSH) + savedScreen(move.screen)
            PendingMove.LogOut -> listOf(MOVE_LOG_OUT)
            is PendingMove.Close -> listOf(MOVE_CLOSE, if (move.refreshSessions) "1" else "0") + savedScreen(move.screen)
            is PendingMove.RemoveSession -> listOf(
                MOVE_REMOVE_SESSION,
                if (move.refreshSessions) "1" else "0",
                move.key.machineId.value,
                move.key.sessionId,
            )
            is PendingMove.FromHome -> if (move.screen == null) listOf(MOVE_HOME_EMPTY) else listOf(MOVE_HOME) + savedScreen(move.screen)
            is PendingMove.ShowSession -> listOf(MOVE_SHOW, move.open.machineId.value, move.open.sessionId, move.open.title)
            is PendingMove.LandMission -> listOf(
                MOVE_LAND_MISSION,
                move.created.machineId.value,
                move.created.sessionId,
                move.created.title,
                if (move.closeOrigin != null) "1" else "0",
            ) + (move.closeOrigin?.let(::savedScreen) ?: emptyList())
        }

        private fun restoredMove(saved: List<String>): PendingMove? = when (saved.firstOrNull()) {
            null -> null
            MOVE_BACK -> PendingMove.Back
            MOVE_PUSH -> readScreen(saved, 1).first?.let(PendingMove::Push)
            MOVE_LOG_OUT -> PendingMove.LogOut
            MOVE_CLOSE -> readScreen(saved, 2).first?.let { PendingMove.Close(it, refreshSessions = saved[1] == "1") }
            MOVE_REMOVE_SESSION -> {
                val machineId = saved.getOrNull(2)?.takeIf(String::isNotBlank)
                val sessionId = saved.getOrNull(3)?.takeIf(String::isNotBlank)
                if (machineId != null && sessionId != null) {
                    PendingMove.RemoveSession(SessionKey(MachineId(machineId), sessionId), refreshSessions = saved.getOrNull(1) == "1")
                } else {
                    null
                }
            }
            MOVE_HOME_EMPTY -> PendingMove.FromHome(null)
            MOVE_HOME -> readScreen(saved, 1).first?.let(PendingMove::FromHome)
            MOVE_SHOW -> readOpenSession(saved, 1)?.let(PendingMove::ShowSession)
            MOVE_LAND_MISSION -> readOpenSession(saved, 1)?.let { created ->
                val closeOrigin = if (saved[4] == "1") readScreen(saved, 5).first else null
                PendingMove.LandMission(created, closeOrigin)
            }
            else -> null
        }

        private const val SETTINGS = "settings"
        private const val SETTINGS_GENERAL = "settings general"
        private const val SETTINGS_APPEARANCE = "settings appearance"
        private const val INBOX = "inbox"
        private const val ALL_SESSIONS = "all sessions"
        private const val AUTOMATIONS = "automations"
        private const val MISSIONS = "missions"
        private const val MISSION = "mission"
        private const val SESSION = "session"
        private const val WORKSTREAM = "workstream"
        private const val MOVE_BACK = "move:back"
        private const val MOVE_PUSH = "move:push"
        private const val MOVE_LOG_OUT = "move:logout"
        private const val MOVE_CLOSE = "move:close"
        private const val MOVE_REMOVE_SESSION = "move:remove-session"
        private const val MOVE_HOME = "move:home"
        private const val MOVE_HOME_EMPTY = "move:home-empty"
        private const val MOVE_SHOW = "move:show"
        private const val MOVE_LAND_MISSION = "move:land-mission"
    }
}

internal class ScreenLeaveHost(
    private val router: NavRouter,
    private val screen: Screen,
) {
    val hasPending: Boolean get() = router.pending != null
    fun register(guard: LeaveGuard): () -> Unit = router.registerLeaveGuard(screen, guard)
    fun proceed() { router.proceedHeld() }
    fun cancel() { router.cancelHeld() }
}

internal val LocalLeaveHost = compositionLocalOf<ScreenLeaveHost?> { null }

internal sealed interface HomeSheet {
    data object Account : HomeSheet
    data class Machine(val id: MachineId) : HomeSheet
    data object NewMission : HomeSheet
    data class SessionActions(val session: OpenSession) : HomeSheet
}

/**
 * The sheet on screen, one at a time. Beside a docked sidebar the sidebar stays tappable under an open sheet, so a sheet opened
 * from it replaces the open one rather than opening under its scrim.
 */
@Stable
internal class HomeSheets(open: HomeSheet? = null) {
    var open by mutableStateOf(open)
        private set

    val machineId: MachineId? get() = (open as? HomeSheet.Machine)?.id
    val sessionActions: OpenSession? get() = (open as? HomeSheet.SessionActions)?.session

    fun isShown(hasMachine: (MachineId) -> Boolean): Boolean = when (val sheet = open) {
        null -> false
        is HomeSheet.Machine -> hasMachine(sheet.id)
        HomeSheet.Account, HomeSheet.NewMission, is HomeSheet.SessionActions -> true
    }

    /** Returns the sheet [sheet] replaced, which the caller dismisses as Back would have. */
    fun show(sheet: HomeSheet): HomeSheet? {
        val replaced = open?.takeIf { it != sheet }
        open = sheet
        return replaced
    }

    /** Closes [sheet] only while it is the one open, so a sheet another replaced cannot close its replacement. */
    fun close(sheet: HomeSheet) {
        if (open == sheet) open = null
    }

    /** Clears a restored machine sheet whose machine is not loaded, so it cannot reappear after navigation moves away. */
    fun clearUnloaded(hasMachine: (MachineId) -> Boolean) {
        val sheet = open as? HomeSheet.Machine ?: return
        if (!hasMachine(sheet.id)) open = null
    }

    companion object {
        val Saver = Saver<HomeSheets, ArrayList<String>>(
            save = { sheets ->
                when (val sheet = sheets.open) {
                    null -> arrayListOf()
                    HomeSheet.Account -> arrayListOf(ACCOUNT)
                    is HomeSheet.Machine -> arrayListOf(MACHINE, sheet.id.value)
                    HomeSheet.NewMission -> arrayListOf(NEW_MISSION)
                    is HomeSheet.SessionActions -> arrayListOf(SESSION_ACTIONS, sheet.session.machineId.value, sheet.session.sessionId, sheet.session.title)
                }
            },
            restore = { saved ->
                HomeSheets(
                    when (saved.firstOrNull()) {
                        ACCOUNT -> HomeSheet.Account
                        MACHINE -> saved.getOrNull(1)?.takeIf(String::isNotEmpty)?.let { HomeSheet.Machine(MachineId(it)) }
                        NEW_MISSION -> HomeSheet.NewMission
                        SESSION_ACTIONS -> {
                            val machineId = saved.getOrNull(1)?.takeIf(String::isNotEmpty)
                            val sessionId = saved.getOrNull(2)?.takeIf(String::isNotEmpty)
                            if (machineId != null && sessionId != null) {
                                HomeSheet.SessionActions(OpenSession(MachineId(machineId), sessionId, saved.getOrNull(3).orEmpty()))
                            } else {
                                null
                            }
                        }
                        else -> null
                    },
                )
            },
        )

        private const val ACCOUNT = "account"
        private const val MACHINE = "machine"
        private const val NEW_MISSION = "new mission"
        private const val SESSION_ACTIONS = "session actions"
    }
}

internal enum class PanelPlacement { Page, Overlay, Beside }

/**
 * Material 3's window width classes, each with the sidebar it gets and where a session's panel goes. [panelTakesSidebar] puts
 * a docked sidebar aside while a panel is open, so the chat keeps its room.
 */
internal enum class WindowClass(val sidebarWidth: Dp, val docksSidebar: Boolean, val panel: PanelPlacement, val panelTakesSidebar: Boolean = false) {
    Compact(332.dp, docksSidebar = false, PanelPlacement.Page),
    Medium(280.dp, docksSidebar = false, PanelPlacement.Overlay),
    Expanded(260.dp, docksSidebar = true, PanelPlacement.Beside, panelTakesSidebar = true),
    Large(300.dp, docksSidebar = true, PanelPlacement.Beside),
    ;

    companion object {
        fun of(width: Dp): WindowClass = when {
            width < 600.dp -> Compact
            width < 840.dp -> Medium
            width < 1200.dp -> Expanded
            else -> Large
        }
    }
}

/**
 * The drawer's state on narrow windows and the docked column's on wide ones. Each keeps its own, so a window that crosses
 * 840dp and back finds the sidebar as it was left there.
 */
@Stable
internal class SidebarState(drawerOpen: Boolean = false, collapsed: Boolean = false) {
    var drawerOpen by mutableStateOf(drawerOpen)
        private set
    var collapsed by mutableStateOf(collapsed)
        private set

    fun shown(window: WindowClass): Boolean = if (window.docksSidebar) !collapsed else drawerOpen

    fun toggle(window: WindowClass) {
        if (window.docksSidebar) collapsed = !collapsed else drawerOpen = !drawerOpen
    }

    fun openDrawer() {
        drawerOpen = true
    }

    fun closeDrawer() {
        drawerOpen = false
    }

    companion object {
        val Saver = Saver<SidebarState, BooleanArray>(
            save = { booleanArrayOf(it.drawerOpen, it.collapsed) },
            restore = { SidebarState(it[0], it[1]) },
        )
    }
}

@Composable
internal fun currentWindowClass(): WindowClass = WindowClass.of(with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() })

/** Opens or collapses the sidebar while it is hidden, for a screen's top bar to offer. Null while the sidebar shows. */
internal val LocalSidebarToggle = compositionLocalOf<(() -> Unit)?> { null }

/** Tells [AdaptiveNav] whether the screen on top has a session panel open, which takes a docked sidebar's place on Expanded. */
internal val LocalPanelOpen = compositionLocalOf<(Boolean) -> Unit> { {} }

internal const val SIDEBAR_TAG = "sidebar"
internal const val CONTENT_TAG = "content"

/**
 * The sidebar beside or over the content, coordinated with [router] and top-level overlays.
 * Back and keyboard focus obey one layer order: Home [overlay] ([overlayShown]), then the
 * narrow-window drawer, then the active screen content, then [NavRouter.requestBack].
 */
@Composable
internal fun AdaptiveNav(
    router: NavRouter,
    sidebarState: SidebarState,
    sidebar: @Composable (toggle: () -> Unit) -> Unit,
    home: @Composable () -> Unit,
    screen: @Composable (Screen) -> Unit,
    overlay: @Composable () -> Unit = {},
    overlayShown: Boolean = false,
) {
    val top = router.top
    val density = LocalDensity.current
    val width = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    val window = WindowClass.of(width)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var panelOpen by remember { mutableStateOf(false) }
    val reportPanel = remember { { open: Boolean -> panelOpen = open } }
    val tabletopSession = LocalFoldPosture.current is FoldPosture.Tabletop && top is Screen.Session
    val sidebarAside = (panelOpen && window.panelTakesSidebar) || (tabletopSession && window.docksSidebar)
    val shown = sidebarState.shown(window)
    val docked = shown && window.docksSidebar && !sidebarAside
    val drawer = shown && !window.docksSidebar
    val toggle = { sidebarState.toggle(window) }
    val drawerWidth = minOf(window.sidebarWidth, width - DRAWER_GAP).coerceAtLeast(1.dp)
    val drawerWidthPx = with(density) { drawerWidth.toPx() }.coerceAtLeast(1f)
    val flingVelocityPx = with(density) { DRAWER_FLING_VELOCITY.toPx() }
    val drawerAnimatable = remember {
        Animatable(if (drawer) 1f else 0f).apply { updateBounds(0f, 1f) }
    }
    var dragProgress by remember { mutableStateOf<Float?>(null) }
    // Holds the release offset across the single frame before LaunchedEffect snaps Animatable, avoiding a one-frame jump.
    var pendingSettleFrom by remember { mutableStateOf<Float?>(null) }
    var pendingSettleVelocity by remember { mutableStateOf<Float?>(null) }
    var settleNonce by remember { mutableIntStateOf(0) }
    var gestureCancelNonce by remember { mutableIntStateOf(0) }
    LaunchedEffect(drawer, window.docksSidebar, settleNonce) {
        val from = pendingSettleFrom
        val velocity = pendingSettleVelocity
        pendingSettleVelocity = null
        if (window.docksSidebar) {
            dragProgress = null
            pendingSettleFrom = null
            drawerAnimatable.snapTo(0f)
        } else {
            if (from != null) {
                drawerAnimatable.snapTo(from)
                pendingSettleFrom = null
            }
            val target = if (drawer) 1f else 0f
            if (drawerAnimatable.value != target) {
                if (velocity != null) {
                    drawerAnimatable.animateTo(target, DrawerFlingSpec, initialVelocity = velocity)
                } else {
                    drawerAnimatable.animateTo(target, DrawerTweenSpec)
                }
            }
        }
    }
    val effectiveProgress = (dragProgress ?: pendingSettleFrom ?: drawerAnimatable.value).coerceIn(0f, 1f)
    val drawerVisible = !window.docksSidebar && (drawer || effectiveProgress > 0f)
    val latestDrawerWidthPx by rememberUpdatedState(drawerWidthPx)
    val latestFlingVelocityPx by rememberUpdatedState(flingVelocityPx)
    val latestEffectiveProgress by rememberUpdatedState(effectiveProgress)
    val latestSidebarState by rememberUpdatedState(sidebarState)
    val dismissDrawer = {
        val from = dragProgress ?: pendingSettleFrom ?: drawerAnimatable.value
        dragProgress = null
        pendingSettleFrom = from
        pendingSettleVelocity = null
        settleNonce++
        gestureCancelNonce++
        sidebarState.closeDrawer()
    }

    BackHandler(enabled = top != null && !overlayShown && !drawerVisible, onBack = { router.requestBack() })
    // One instance for both places, so its scroll and collapsed groups survive crossing 840dp, and saved state for the
    // drawer, which leaves the composition each time it closes.
    val currentSidebar by rememberUpdatedState(sidebar)
    val sidebarSaved = rememberSaveableStateHolder()
    val sidebarContent = remember { movableContentOf { onToggle: () -> Unit -> sidebarSaved.SaveableStateProvider(SIDEBAR_TAG) { currentSidebar(onToggle) } } }
    val leaveHost = top?.let { active -> remember(router, active.routeKey()) { ScreenLeaveHost(router, active) } }
    var sidebarFocused by remember { mutableStateOf(false) }
    val sidebarHasFocus = docked && sidebarFocused
    Box(
        Modifier
            .fillMaxSize()
            .drawerSwipeGesture(
                enabled = !window.docksSidebar && !overlayShown,
                isRtl = isRtl,
                cancelKey = gestureCancelNonce,
                drawerWidthPx = { latestDrawerWidthPx },
                currentProgress = { latestEffectiveProgress },
                onDragStart = {
                    pendingSettleFrom = null
                    pendingSettleVelocity = null
                    dragProgress = latestEffectiveProgress
                },
                onDragDelta = { fractionDelta ->
                    val base = dragProgress ?: latestEffectiveProgress
                    dragProgress = (base + fractionDelta).coerceIn(0f, 1f)
                },
                onDragEnd = { signedVelocityPx ->
                    val releasedAt = dragProgress ?: latestEffectiveProgress
                    val targetOpen = when {
                        signedVelocityPx > latestFlingVelocityPx -> true
                        signedVelocityPx < -latestFlingVelocityPx -> false
                        else -> releasedAt >= 0.5f
                    }
                    pendingSettleFrom = releasedAt
                    pendingSettleVelocity = (signedVelocityPx / latestDrawerWidthPx)
                        .coerceIn(-MAX_FLING_VELOCITY_FRACTION, MAX_FLING_VELOCITY_FRACTION)
                    dragProgress = null
                    settleNonce++
                    if (targetOpen) latestSidebarState.openDrawer() else latestSidebarState.closeDrawer()
                },
                onDragCancel = {
                    val releasedAt = dragProgress ?: return@drawerSwipeGesture
                    pendingSettleFrom = releasedAt
                    pendingSettleVelocity = 0f
                    dragProgress = null
                    settleNonce++
                },
            ),
    ) {
        Row(Modifier.fillMaxSize()) {
            if (docked) {
                DisposableEffect(Unit) { onDispose { sidebarFocused = false } }
                Box(
                    Modifier
                        .width(window.sidebarWidth)
                        .fillMaxHeight()
                        .consumeWindowInsets(endInsets)
                        .onFocusChanged { sidebarFocused = it.hasFocus }
                        .testTag(SIDEBAR_TAG),
                ) { sidebarContent(toggle) }
                Box(Modifier.width(PaneBorder).fillMaxHeight().background(FactoryTheme.colors.borderOuter))
            }
            // The content is called from one place at every size, so its saved state (draft, tab, scroll) is found again after a resize.
            Box(Modifier.weight(1f).fillMaxHeight().then(if (docked) Modifier.consumeWindowInsets(startInsets) else Modifier).testTag(CONTENT_TAG)) {
                CompositionLocalProvider(
                    LocalSurfaceFocus provides SurfaceFocus(
                        covered = overlayShown || drawerVisible,
                        autoFocusApprovals = false,
                        siblingFocused = sidebarHasFocus,
                    ),
                    LocalLeaveHost provides leaveHost,
                    LocalSidebarToggle provides toggle.takeIf { !docked && !sidebarAside },
                    LocalPanelOpen provides reportPanel,
                ) {
                    if (top != null) screen(top) else home()
                }
            }
        }
        if (drawerVisible) {
            Scrim(
                onClick = dismissDrawer,
                modifier = Modifier.graphicsLayer { alpha = effectiveProgress },
            )
            // Registered as the drawer shows, so Back reaches it before any handler the content under it composed earlier. A sheet
            // opened from the drawer stays first even when a resize hid the drawer and showed it again after the sheet.
            BackHandler(enabled = drawerVisible && !overlayShown, onBack = dismissDrawer)
            val slideSign = if (isRtl) 1f else -1f
            Box(
                Modifier
                    .width(drawerWidth)
                    .fillMaxHeight()
                    .graphicsLayer { translationX = slideSign * (1f - effectiveProgress) * drawerWidthPx }
                    .background(FactoryTheme.colors.page)
                    .pointerInput(Unit) {}
                    .testTag(SIDEBAR_TAG),
            ) {
                // A live resize past 840dp docks the sidebar while this drawer still slides out, and one sidebar may compose at a time.
                if (!docked) sidebarContent(toggle)
            }
        }
        Box(Modifier.fillMaxSize().padding(start = if (docked) window.sidebarWidth + PaneBorder else 0.dp)) {
            CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(covered = false, autoFocusApprovals = false)) {
                overlay()
            }
        }
    }
}

private fun Modifier.drawerSwipeGesture(
    enabled: Boolean,
    isRtl: Boolean,
    cancelKey: Int,
    drawerWidthPx: () -> Float,
    currentProgress: () -> Float,
    onDragStart: () -> Unit,
    onDragDelta: (Float) -> Unit,
    onDragEnd: (signedVelocityPx: Float) -> Unit,
    onDragCancel: () -> Unit,
): Modifier = if (!enabled) {
    this
} else {
    pointerInput(isRtl, cancelKey) {
        val touchSlop = viewConfiguration.touchSlop
        val directionSign = if (isRtl) -1f else 1f
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val pointerId = down.id
            val velocityTracker = VelocityTracker()
            velocityTracker.addPointerInputChange(down)

            var totalDx = 0f
            var totalDy = 0f
            var dragClaimed = false
            val startProgress = currentProgress()

            try {
                // Main pass runs child-first so horizontal and vertical scrollables claim their gestures before the drawer.
                while (!dragClaimed) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                    if (!change.pressed || change.isConsumed) break
                    val delta = change.positionChange()
                    totalDx += delta.x
                    totalDy += delta.y
                    val absDx = abs(totalDx)
                    val absDy = abs(totalDy)
                    if (absDy > touchSlop && absDy >= absDx) break
                    if (absDx > touchSlop && absDx > absDy) {
                        val signedDx = totalDx * directionSign
                        val canMove = (signedDx > 0f && startProgress < 1f) || (signedDx < 0f && startProgress > 0f)
                        if (!canMove) break
                        change.consume()
                        dragClaimed = true
                        onDragStart()
                        val initialSigned = signedDx - touchSlop * sign(signedDx)
                        if (initialSigned != 0f) onDragDelta(initialSigned / drawerWidthPx())
                        velocityTracker.addPointerInputChange(change)
                    }
                }

                if (!dragClaimed) return@awaitEachGesture

                // Initial pass runs parent-first once claimed, keeping child scrollables and click targets from stealing the drag.
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                    if (!change.pressed) {
                        change.consume()
                        velocityTracker.addPointerInputChange(change)
                        val signedVelocityPx = velocityTracker.calculateVelocity().x * directionSign
                        onDragEnd(signedVelocityPx)
                        dragClaimed = false
                        break
                    }
                    val signedDelta = change.positionChange().x * directionSign
                    change.consume()
                    velocityTracker.addPointerInputChange(change)
                    if (signedDelta != 0f) onDragDelta(signedDelta / drawerWidthPx())
                }
            } finally {
                if (dragClaimed) onDragCancel()
            }
        }
    }
}

@Composable
internal fun Scrim(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (FactoryTheme.colors.isDark) 0.6f else 0.32f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
    )
}

internal val PaneBorder = 1.dp

private val DRAWER_GAP = 56.dp
private const val DRAWER_MILLIS = 220
private val DRAWER_FLING_VELOCITY = 400.dp
private const val MAX_FLING_VELOCITY_FRACTION = 10f
private val DrawerEasing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
private val DrawerTweenSpec = tween<Float>(DRAWER_MILLIS, easing = DrawerEasing)
private val DrawerFlingSpec = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)

private val endInsets @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.End)
private val startInsets @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Start)

@Composable
internal fun SidebarToggle(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.sidebar_toggle)
    Box(
        modifier.size(48.dp).clickable(role = Role.Button, onClickLabel = label, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(painterResource(R.drawable.ic_panel_left), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(FactoryTheme.colors.textSecondary))
    }
}

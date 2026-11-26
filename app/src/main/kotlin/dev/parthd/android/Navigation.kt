package dev.parthd.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.components.LocalCovered
import dev.parthd.android.ui.theme.FactoryTheme

/** A screen over the New session screen. The sidebar's sheets are not screens; they draw over whatever is open. */
internal sealed interface Screen {
    data object Settings : Screen
    data object SettingsGeneral : Screen
    data object SettingsAppearance : Screen
    data object Inbox : Screen
    data object AllSessions : Screen
    data object Missions : Screen
    data class Mission(val open: OpenSession) : Screen
    data class Session(val open: OpenSession) : Screen

    /** A workstream by its orchestrator's id. [machineId] is the listed machine the orchestrator runs on, found when it opened. */
    data class Workstream(val id: String, val title: String, val machineId: String?) : Screen
}

/** The same screen, whatever title it has learned since it opened. */
private fun Screen.sameAs(other: Screen): Boolean = when (this) {
    is Screen.Session -> other is Screen.Session && open.sameSession(other.open)
    is Screen.Mission -> other is Screen.Mission && open.sameSession(other.open)
    is Screen.Workstream -> other is Screen.Workstream && id == other.id
    else -> this == other
}

private fun OpenSession.sameSession(other: OpenSession) = machineId == other.machineId && sessionId == other.sessionId

/**
 * The screens over the New session screen, bottom first. Empty is New session alone. Every window size draws the top screen,
 * so a resize changes only where the sidebar goes.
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

    /** A tap in the sidebar replaces what is open, with [screen] or, when null, the New session screen. */
    fun fromHome(screen: Screen?): NavStack = when {
        screen == null -> NavStack()
        screens.size == 1 && screens[0].sameAs(screen) -> this
        else -> NavStack(listOf(screen))
    }

    /** A tap inside an open screen opens over it, so Back returns to it. */
    fun push(screen: Screen): NavStack = NavStack(screens + screen)

    fun pop(): NavStack = NavStack(screens.dropLast(1))

    /** [screen] in place of the same screen, once it learned what it did not know when it opened. */
    fun learned(screen: Screen): NavStack = NavStack(screens.map { if (it.sameAs(screen)) screen else it })

    /** Back or a close from [screen]. A callback can land after its screen left the top, and must not close what replaced it. */
    fun close(screen: Screen): NavStack = if (top?.sameAs(screen) == true) pop() else this

    /** A started, forked, or handed-off session, or a notification's, replaces the session on top or opens over any other screen. */
    fun showSession(open: OpenSession): NavStack {
        val top = top
        if (top is Screen.Session && top.open.sameSession(open)) return this
        return NavStack((if (top is Screen.Session) screens.dropLast(1) else screens) + Screen.Session(open))
    }

    /** A created mission opens over Mission Control, which comes back under it when it was not open. */
    fun landMission(created: OpenSession): NavStack {
        val missions = screens.indexOf(Screen.Missions)
        val under = if (missions >= 0) screens.take(missions + 1) else screens + Screen.Missions
        return NavStack(under + Screen.Mission(created))
    }

    /** The screens here that [next] no longer holds, whose chats and searches end. */
    fun closedBy(next: NavStack): List<Screen> = screens.filter { old -> next.screens.none { it.sameAs(old) } }

    companion object {
        /** Saved across rotation and process death as a flat list of strings, a kind and then a session's three fields. */
        val Saver = Saver<NavStack, ArrayList<String>>(
            save = { stack -> ArrayList(stack.screens.flatMap(::saved)) },
            restore = { NavStack(restored(it)) },
        )

        private fun saved(screen: Screen): List<String> = when (screen) {
            Screen.Settings -> listOf(SETTINGS)
            Screen.SettingsGeneral -> listOf(SETTINGS_GENERAL)
            Screen.SettingsAppearance -> listOf(SETTINGS_APPEARANCE)
            Screen.Inbox -> listOf(INBOX)
            Screen.AllSessions -> listOf(ALL_SESSIONS)
            Screen.Missions -> listOf(MISSIONS)
            is Screen.Mission -> listOf(MISSION, screen.open.machineId, screen.open.sessionId, screen.open.title)
            is Screen.Session -> listOf(SESSION, screen.open.machineId, screen.open.sessionId, screen.open.title)
            is Screen.Workstream -> listOf(WORKSTREAM, screen.id, screen.title, screen.machineId.orEmpty())
        }

        private fun restored(saved: List<String>): List<Screen> {
            val screens = mutableListOf<Screen>()
            var at = 0
            while (at < saved.size) {
                val kind = saved[at]
                if (kind == MISSION || kind == SESSION) {
                    val open = OpenSession(saved[at + 1], saved[at + 2], saved[at + 3])
                    screens += if (kind == MISSION) Screen.Mission(open) else Screen.Session(open)
                    at += 4
                } else if (kind == WORKSTREAM) {
                    screens += Screen.Workstream(saved[at + 1], saved[at + 2], saved[at + 3].ifEmpty { null })
                    at += 4
                } else {
                    screens += when (kind) {
                        SETTINGS -> Screen.Settings
                        SETTINGS_GENERAL -> Screen.SettingsGeneral
                        SETTINGS_APPEARANCE -> Screen.SettingsAppearance
                        INBOX -> Screen.Inbox
                        ALL_SESSIONS -> Screen.AllSessions
                        else -> Screen.Missions
                    }
                    at += 1
                }
            }
            return screens
        }

        private const val SETTINGS = "settings"
        private const val SETTINGS_GENERAL = "settings general"
        private const val SETTINGS_APPEARANCE = "settings appearance"
        private const val INBOX = "inbox"
        private const val ALL_SESSIONS = "all sessions"
        private const val MISSIONS = "missions"
        private const val MISSION = "mission"
        private const val SESSION = "session"
        private const val WORKSTREAM = "workstream"
    }
}

/** Moves to [next] and ends what each screen leaving the stack held open: a session's or a mission's chat, or All sessions' search. */
internal fun NavStack.moveTo(next: NavStack, closeChat: (machineId: String, sessionId: String) -> Unit, clearSearch: () -> Unit): NavStack {
    // A mission and a session screen for one session share its chat, so the chat ends only when neither stays.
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

/** One of the sheets the sidebar opens over what is open. */
internal sealed interface HomeSheet {
    data object Account : HomeSheet
    data class Machine(val id: String) : HomeSheet
    data object NewMission : HomeSheet
}

/**
 * The sheet on screen, one at a time. Beside a docked sidebar the sidebar stays tappable under an open sheet, so a sheet opened
 * from it replaces the open one rather than opening under its scrim.
 */
@Stable
internal class HomeSheets(open: HomeSheet? = null) {
    var open by mutableStateOf(open)
        private set

    val machineId: String? get() = (open as? HomeSheet.Machine)?.id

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

    companion object {
        val Saver = Saver<HomeSheets, ArrayList<String>>(
            save = { sheets ->
                when (val sheet = sheets.open) {
                    null -> arrayListOf()
                    HomeSheet.Account -> arrayListOf(ACCOUNT)
                    is HomeSheet.Machine -> arrayListOf(MACHINE, sheet.id)
                    HomeSheet.NewMission -> arrayListOf(NEW_MISSION)
                }
            },
            restore = { saved ->
                HomeSheets(
                    when (saved.firstOrNull()) {
                        ACCOUNT -> HomeSheet.Account
                        MACHINE -> HomeSheet.Machine(saved[1])
                        NEW_MISSION -> HomeSheet.NewMission
                        else -> null
                    },
                )
            },
        )

        private const val ACCOUNT = "account"
        private const val MACHINE = "machine"
        private const val NEW_MISSION = "new mission"
    }
}

/** Where a session's panel goes: in place of the chat, over its right side, or beside it. */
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

/** The class of the app window, which decides where the sidebar and a session's panel go. */
@Composable
internal fun currentWindowClass(): WindowClass = WindowClass.of(with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() })

/** Opens or collapses the sidebar while it is hidden, for a screen's top bar to offer. Null while the sidebar shows. */
internal val LocalSidebarToggle = compositionLocalOf<(() -> Unit)?> { null }

/** Tells [AdaptiveNav] whether the screen on top has a session panel open, which takes a docked sidebar's place on Expanded. */
internal val LocalPanelOpen = compositionLocalOf<(Boolean) -> Unit> { {} }

internal const val SIDEBAR_TAG = "sidebar"
internal const val CONTENT_TAG = "content"

/**
 * The sidebar beside or over the content: [home], the New session screen, with nothing open, else the [stack]'s top screen.
 * Expanded and Large windows dock it, Compact and Medium draw it as a drawer over a scrim. [overlay] holds the sidebar's sheets,
 * which [overlayShown] says are open, over the content alone. Back closes the drawer, then pops the stack; with nothing open it
 * leaves the app. A session panel the content reports through [LocalPanelOpen] puts the docked sidebar aside where the window
 * class says, and the sidebar comes back as it was when the panel closes.
 */
@Composable
internal fun AdaptiveNav(
    stack: NavStack,
    sidebarState: SidebarState,
    onBack: () -> Unit,
    sidebar: @Composable (toggle: () -> Unit) -> Unit,
    home: @Composable () -> Unit,
    screen: @Composable (Screen) -> Unit,
    overlay: @Composable () -> Unit = {},
    overlayShown: Boolean = false,
) {
    val top = stack.top
    val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    val window = WindowClass.of(width)
    // Not saved: the screen reports its panel again as it composes after a recreation.
    var panelOpen by remember { mutableStateOf(false) }
    val reportPanel = remember { { open: Boolean -> panelOpen = open } }
    val sidebarAside = panelOpen && window.panelTakesSidebar
    val shown = sidebarState.shown(window)
    val docked = shown && window.docksSidebar && !sidebarAside
    val drawer = shown && !window.docksSidebar
    val toggle = { sidebarState.toggle(window) }
    BackHandler(enabled = top != null, onBack = onBack)
    // One instance for both places, so its scroll and collapsed groups survive crossing 840dp, and saved state for the
    // drawer, which leaves the composition each time it closes.
    val currentSidebar by rememberUpdatedState(sidebar)
    val sidebarSaved = rememberSaveableStateHolder()
    val sidebarContent = remember { movableContentOf { onToggle: () -> Unit -> sidebarSaved.SaveableStateProvider(SIDEBAR_TAG) { currentSidebar(onToggle) } } }
    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize()) {
            if (docked) {
                Box(Modifier.width(window.sidebarWidth).fillMaxHeight().consumeWindowInsets(endInsets).testTag(SIDEBAR_TAG)) { sidebarContent(toggle) }
                Box(Modifier.width(PaneBorder).fillMaxHeight().background(FactoryTheme.colors.borderOuter))
            }
            // The content is called from one place at every size, so its saved state (draft, tab, scroll) is found again after a resize.
            Box(Modifier.weight(1f).fillMaxHeight().then(if (docked) Modifier.consumeWindowInsets(startInsets) else Modifier).testTag(CONTENT_TAG)) {
                CompositionLocalProvider(
                    LocalCovered provides overlayShown,
                    LocalSidebarToggle provides toggle.takeIf { !docked && !sidebarAside },
                    LocalPanelOpen provides reportPanel,
                ) {
                    if (top != null) screen(top) else home()
                }
            }
        }
        AnimatedVisibility(drawer, enter = fadeIn(tween(DRAWER_MILLIS)), exit = fadeOut(tween(DRAWER_MILLIS))) {
            Scrim(onClick = sidebarState::closeDrawer)
        }
        AnimatedVisibility(
            drawer,
            enter = slideInHorizontally(tween(DRAWER_MILLIS)) { -it },
            exit = slideOutHorizontally(tween(DRAWER_MILLIS)) { -it },
        ) {
            // Registered as the drawer shows, so Back reaches it before any handler the content under it composed earlier. A sheet
            // opened from the drawer stays first even when a resize hid the drawer and showed it again after the sheet.
            BackHandler(enabled = drawer && !overlayShown, onBack = sidebarState::closeDrawer)
            Box(
                Modifier
                    .width(minOf(window.sidebarWidth, width - DRAWER_GAP))
                    .fillMaxHeight()
                    .background(FactoryTheme.colors.page)
                    .testTag(SIDEBAR_TAG),
            ) {
                // A live resize past 840dp docks the sidebar while this drawer still slides out, and one sidebar may compose at a time.
                if (!docked) sidebarContent(toggle)
            }
        }
        Box(Modifier.fillMaxSize().padding(start = if (docked) window.sidebarWidth + PaneBorder else 0.dp)) { overlay() }
    }
}

/** Dims what is under a drawer or an overlay, and closes it on a tap. */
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

/** Material's drawer leaves at least this much of the content showing beside it. */
private val DRAWER_GAP = 56.dp
private const val DRAWER_MILLIS = 220

// The pane on each side of the border keeps only the system insets on its own outer edge.
private val endInsets @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.End)
private val startInsets @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Start)

/** The sidebar's open and close button, lucide's panel-left. */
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

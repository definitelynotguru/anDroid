package dev.parthd.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalCovered
import dev.parthd.android.ui.theme.FactoryTheme

/** A screen over Home. Home's own sheets are not screens; they draw over whatever is open. */
internal sealed interface Screen {
    data object Settings : Screen
    data object Inbox : Screen
    data object AllSessions : Screen
    data object Missions : Screen
    data class Mission(val open: OpenSession) : Screen
    data class Session(val open: OpenSession) : Screen
}

/** The same screen, whatever title it has learned since it opened. */
private fun Screen.sameAs(other: Screen): Boolean = when (this) {
    is Screen.Session -> other is Screen.Session && open.sameSession(other.open)
    is Screen.Mission -> other is Screen.Mission && open.sameSession(other.open)
    else -> this == other
}

private fun OpenSession.sameSession(other: OpenSession) = machineId == other.machineId && sessionId == other.sessionId

/**
 * The screens over Home, bottom first. Empty is Home alone. One pane draws the top screen and two panes draw Home beside it,
 * so crossing 840dp changes only the layout.
 */
@Immutable
internal data class NavStack(val screens: List<Screen> = emptyList()) {
    val top: Screen? get() = screens.lastOrNull()

    /** The session on screen, a mission's included, which Home marks as selected and which counts as read. */
    val session: OpenSession? get() = when (val top = top) {
        is Screen.Session -> top.open
        is Screen.Mission -> top.open
        else -> null
    }

    /** A tap in Home replaces what is open. One pane shows Home only over an empty stack, so there it opens [screen] over Home. */
    fun fromHome(screen: Screen): NavStack = if (screens.size == 1 && screens[0].sameAs(screen)) this else NavStack(listOf(screen))

    /** A tap inside an open screen opens over it, so Back returns to it. */
    fun push(screen: Screen): NavStack = NavStack(screens + screen)

    fun pop(): NavStack = NavStack(screens.dropLast(1))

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
            Screen.Inbox -> listOf(INBOX)
            Screen.AllSessions -> listOf(ALL_SESSIONS)
            Screen.Missions -> listOf(MISSIONS)
            is Screen.Mission -> listOf(MISSION, screen.open.machineId, screen.open.sessionId, screen.open.title)
            is Screen.Session -> listOf(SESSION, screen.open.machineId, screen.open.sessionId, screen.open.title)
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
                } else {
                    screens += when (kind) {
                        SETTINGS -> Screen.Settings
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
        private const val INBOX = "inbox"
        private const val ALL_SESSIONS = "all sessions"
        private const val MISSIONS = "missions"
        private const val MISSION = "mission"
        private const val SESSION = "session"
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
    else -> null
}

/** One of the sheets Home opens over what is open. */
internal sealed interface HomeSheet {
    data class Machine(val id: String) : HomeSheet
    data object NewSession : HomeSheet
    data object NewMission : HomeSheet
}

/**
 * The Home sheet on screen, one at a time. In two panes Home stays tappable beside an open sheet, so a sheet opened from it
 * replaces the open one rather than opening under its scrim.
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
                    is HomeSheet.Machine -> arrayListOf(MACHINE, sheet.id)
                    HomeSheet.NewSession -> arrayListOf(NEW_SESSION)
                    HomeSheet.NewMission -> arrayListOf(NEW_MISSION)
                }
            },
            restore = { saved ->
                HomeSheets(
                    when (saved.firstOrNull()) {
                        MACHINE -> HomeSheet.Machine(saved[1])
                        NEW_SESSION -> HomeSheet.NewSession
                        NEW_MISSION -> HomeSheet.NewMission
                        else -> null
                    },
                )
            },
        )

        private const val MACHINE = "machine"
        private const val NEW_SESSION = "new session"
        private const val NEW_MISSION = "new mission"
    }
}

internal const val HOME_PANE_TAG = "home pane"
internal const val DETAIL_PANE_TAG = "detail pane"

/**
 * Home, the [stack]'s top screen, and [overlay], Home's sheets, which [overlayShown] says are open. At 840dp and wider Home is a left pane and the rest draws to its
 * right, [empty] when nothing is open. Back pops the stack; with nothing open it leaves the app.
 */
@Composable
internal fun AdaptiveNav(
    stack: NavStack,
    onBack: () -> Unit,
    home: @Composable () -> Unit,
    screen: @Composable (Screen) -> Unit,
    empty: @Composable () -> Unit,
    overlay: @Composable () -> Unit = {},
    overlayShown: Boolean = false,
) {
    val top = stack.top
    val twoPanes = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } >= TWO_PANES_MIN_WIDTH
    BackHandler(enabled = top != null, onBack = onBack)
    // Each slot is called from one place at both widths, so its saved state (draft, tab, scroll) is found again after crossing 840dp.
    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize()) {
            if (twoPanes || top == null) {
                Box(
                    Modifier
                        .then(if (twoPanes) Modifier.width(HomePaneWidth).consumeWindowInsets(endInsets) else Modifier.weight(1f))
                        .fillMaxHeight()
                        .testTag(HOME_PANE_TAG),
                ) { home() }
            }
            if (twoPanes) Box(Modifier.width(PaneBorder).fillMaxHeight().background(FactoryTheme.colors.borderOuter))
            val right = Modifier.weight(1f).fillMaxHeight().then(if (twoPanes) Modifier.consumeWindowInsets(startInsets) else Modifier)
            if (top != null) {
                Box(right.testTag(DETAIL_PANE_TAG)) { CompositionLocalProvider(LocalCovered provides overlayShown) { screen(top) } }
            } else if (twoPanes) {
                Box(right.background(FactoryTheme.colors.page)) { empty() }
            }
        }
        Box(Modifier.fillMaxSize().padding(start = if (twoPanes) HomePaneWidth + PaneBorder else 0.dp)) { overlay() }
    }
}

/** Android's expanded width class starts here. */
private val TWO_PANES_MIN_WIDTH = 840.dp
private val HomePaneWidth = 320.dp
private val PaneBorder = 1.dp

// The pane on each side of the border keeps only the system insets on its own outer edge.
private val endInsets @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.End)
private val startInsets @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Start)

/** The right pane with nothing open. Desktop has no such pane, so the copy is ours. */
@Composable
internal fun EmptyPane(onNewSession: () -> Unit, canStart: Boolean) {
    val colors = FactoryTheme.colors
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        BasicText(stringResource(R.string.two_pane_empty), style = FactoryTheme.type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center))
        FactoryButton(stringResource(R.string.new_session), onNewSession, enabled = canStart)
    }
}

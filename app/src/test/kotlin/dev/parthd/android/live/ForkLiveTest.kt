package dev.parthd.android.live

import dev.parthd.android.MachineId

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.Forked
import dev.parthd.android.chat.headerTitle
import dev.parthd.android.home.Account
import dev.parthd.android.home.Connection
import dev.parthd.android.home.Sidebar
import dev.parthd.android.screens.saveShot
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.ConcurrentLinkedQueue

/** What the sidebar shows right after a fork, against a real daemon: `scripts/live-lanes.sh run <port> '*ForkLiveTest*'`. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h914dp-xxhdpi")
class ForkLiveTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun lane01HomeListsTheCopyUnderItsChosenTitleRightAfterAFork() = LiveDaemon().use { live ->
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val forks = ConcurrentLinkedQueue<Forked>()
        try {
            val id = live.newSession("anDroid fork home").sessionId
            runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, "Kept so the session is listed", skipAgentLoop = true)) }
            val sessions = SessionsRepository(repoScope, live.connections, MutableStateFlow(mapOf(MachineId(LIVE_MACHINE) to "Live daemon")))
            val chats = ChatSessions(
                chatScope,
                live.connections,
                live.credentials,
                live.broker,
                onForked = { key, title, cwd ->
                    sessions.markForked(key, title, cwd)
                    sessions.refresh()
                },
            )
            fun listed(sessionId: String) = (sessions.state.value as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }?.firstOrNull { it.id == sessionId }
            runBlocking { withTimeout(60_000) { while (listed(id) == null) delay(200) } }
            val source = chats.open(LIVE_MACHINE, id)
            runBlocking { withTimeout(30_000) { source.status.first { it == ChatStatus.Ready } } }
            repoScope.launch {
                source.forks.collect { forked ->
                    forks += forked
                    // Mirrors MainActivity closing the source chat as soon as Fork navigates to the copy.
                    chats.close(LIVE_MACHINE, id)
                }
            }
            source.fork("[Fork] anDroid fork home")
            val started = System.currentTimeMillis()
            val copy = runBlocking {
                withTimeout(30_000) { while (forks.isEmpty()) delay(50) }
                val forked = forks.single()
                assertEquals("[Fork] anDroid fork home", forked.title)
                val opened = chats.open(LIVE_MACHINE, forked.sessionId)
                assertEquals("[Fork] anDroid fork home", headerTitle(opened.state.value.title, forked.title, opened.state.value.items, opened.state.value.cwd))
                withTimeout(2_000) { while (listed(forked.sessionId) == null) delay(20) }
                assertEquals("[Fork] anDroid fork home", listed(forked.sessionId)?.title)
                withTimeout(30_000) { opened.status.first { it == ChatStatus.Ready } }
                opened
            }
            val forked = forks.single()
            println("LIVE t+${System.currentTimeMillis() - started}ms copy listed as ${listed(forked.sessionId)?.title}, loaded title=${copy.state.value.title}")
            assertEquals("[Fork] anDroid fork home", headerTitle(copy.state.value.title, forked.title, copy.state.value.items, copy.state.value.cwd))
            compose.setContent {
                val state by sessions.state.collectAsState()
                FactoryTheme {
                    Box(Modifier.width(332.dp).background(FactoryTheme.colors.page)) {
                        Sidebar(
                            sessions = state, account = Account("Live"), connection = Connection.One("Live daemon"), inboxCount = 0,
                            onToggle = {}, onNewSession = {}, onSearch = {}, onMissions = {}, onInbox = {}, onSession = {},
                            onAccount = {}, onSettings = {},
                        )
                    }
                }
            }
            compose.waitForIdle()
            compose.saveShot("119-fork-home", live.shots)
            assertEquals("[Fork] anDroid fork home", listed(forked.sessionId)?.title)
        } finally {
            runBlocking { forks.forEach { runCatching { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(it.sessionId, force = true), LiveDaemon.CALL_TIMEOUT) } } }
            chatScope.cancel()
            repoScope.cancel()
        }
    }
}

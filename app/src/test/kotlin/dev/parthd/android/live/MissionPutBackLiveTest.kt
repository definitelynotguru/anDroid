package dev.parthd.android.live

import dev.parthd.android.MachineId

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.missions.MISSION_TAG
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.missions.MissionControls
import dev.parthd.android.missions.MissionScreen
import dev.parthd.android.missions.ROLE_ORCHESTRATOR
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.NoParams
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionTag
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.noties.jlatexmath.JLatexMathAndroid
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A mission's put back after its load fails, against a real daemon, run with
 * `scripts/live-lanes.sh run <port> '*MissionPutBackLiveTest*'`.
 *
 * The phone reaches the daemon through [Proxy], which passes every frame both ways except the
 * first mission settings put back after a load answer: it refuses it itself or drops the phone's
 * socket instead of forwarding it. The daemon's load, its echo, and its silent drop stay real.
 * Each lane opens the sheet before the load, reads the sheet, then reads the session's values back
 * through the desktop connection, which also sends the echo that would correct the sheet.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class MissionPutBackLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    @Test
    fun aPutBackRefusedOnceLandsOnTheNextTry() {
        val run = putBack(13, Fault.Refuse(times = 1), "put-back-refused-once")
        assertEquals("the sheet and the daemon disagree", run.session, run.shown)
        assertEquals("the mission lost its settings", run.wanted, run.session)
    }

    @Test
    fun aPutBackThatIsAlwaysRefusedShowsTheSettingsTheMissionRunsOn() {
        val run = putBack(14, Fault.Refuse(times = Int.MAX_VALUE), "put-back-refused")
        assertEquals("the sheet and the daemon disagree", run.session, run.shown)
        assertTrue("the sheet does not say the settings were not restored", run.notice)
    }

    @Test
    fun aPutBackCutOffByASocketDropLandsAfterTheReconnect() {
        val run = putBack(15, Fault.Drop, "put-back-socket-drop")
        assertEquals("the sheet and the daemon disagree", run.session, run.shown)
        assertEquals("the mission lost its settings", run.wanted, run.session)
    }

    private class Run(val wanted: MissionSettings, val session: MissionSettings, val shown: MissionSettings?, val notice: Boolean)

    private fun putBack(lane: Int, fault: Fault, shot: String): Run {
        val live = live()
        val scope = scope()
        val id = orchestrator(live, "anDroid live put back $shot")
        val echoes = Echoes(scope, live.connection, id)
        val defaults = runBlocking { live.connection.call(DaemonMethods.GetDefaultSettings, NoParams) }.missionSettings ?: MissionSettings()
        // Away from the defaults, so a sheet or session on the defaults cannot pass.
        setMission(live, id, MissionSettings(validationWorkerModel = NonBlankString(LIVE_MODEL), validationWorkerReasoningEffort = "off", skipScrutiny = defaults.skipScrutiny != true, skipUserTesting = defaults.skipUserTesting != true))
        val wanted = sessionValues(live, id, echoes)

        val proxy = Proxy(url, fault).also { proxy -> cleanups += { proxy.close() } }
        val phone = phoneConnection(live, scope, proxy.url)
        val sheetOn = MutableStateFlow(false)
        val chatOn = MutableStateFlow(false)
        val chat = ChatController(LIVE_MACHINE, id, mirrored(scope, chatOn, phone), live.credentials, live.broker, scope)
        val controls = MissionControls(MachineId(LIVE_MACHINE), id, mirrored(scope, sheetOn, phone), scope)
        show { MissionScreen(chat, null, "Live put back", { null }, {}, {}, controls) }
        compose.onNodeWithContentDescription("Mission settings").performClick()
        compose.waitForIdle()
        // The sheet follows before the load goes out, so the load's echo reaches it, as when the sheet stays open through a reconnect.
        sheetOn.value = true
        compose.waitUntil(CHANGE_MS) { proxy.reads > 0 }
        chatOn.value = true
        compose.waitUntil(LOAD_MS) { proxy.faults > 0 }
        // Long enough for every try, a reconnect and its load, and a late drop.
        Thread.sleep(SETTLE_MS)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready && !controls.busy }
        compose.waitForIdle()
        val shown = controls.settings.value.settings
        val notice = count(NOT_RESTORED) > 0
        if (notice) compose.onNodeWithText(NOT_RESTORED, substring = true, useUnmergedTree = true).performScrollTo()
        capture(live, shot, lane)
        val session = sessionValues(live, id, echoes)
        println("LIVE lane $lane fault=$fault putBacks=${proxy.putBacks} faults=${proxy.faults} sockets=${proxy.sockets}")
        println("LIVE lane $lane defaults=$defaults")
        println("LIVE lane $lane wanted=$wanted")
        println("LIVE lane $lane session=$session")
        println("LIVE lane $lane shown=$shown notice=$notice status=${chat.status.value}")
        println("LIVE lane $lane verdict sheetMatchesDaemon=${shown == session} settingsLanded=${session == wanted}")
        return Run(wanted, session, shown, notice)
    }

    /** The phone's stretch in the map only while [on] and its socket is up, as MachinesRepository maps it. */
    private fun mirrored(scope: CoroutineScope, on: StateFlow<Boolean>, phone: DaemonConnection): StateFlow<Map<MachineId, ReadyStretch>> =
        combine(on, phone.readyStretch) { on, stretch -> if (on && stretch != null) mapOf(MachineId(LIVE_MACHINE) to stretch) else emptyMap() }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private fun live() = LiveDaemon().also { opened = it }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }

    private fun phoneConnection(live: LiveDaemon, scope: CoroutineScope, proxyUrl: String): DaemonConnection {
        val client = OkHttpClient()
        cleanups += {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        val connection = DaemonConnection(Endpoint.Direct(proxyUrl), DaemonCredential.ApiKey(apiKey), client, live.broker.handlersFor(MachineId(LIVE_MACHINE)), scope)
        cleanups += { connection.close() }
        connection.connect()
        val state = runBlocking { withTimeoutOrNull(LiveDaemon.CONNECT_TIMEOUT) { connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Offline } } }
        check(state is ConnectionState.Ready) { "the phone's connection through the proxy did not get ready: $state" }
        return connection
    }

    private fun orchestrator(live: LiveDaemon, title: String): String {
        val id = UUID.randomUUID().toString()
        cleanups += {
            runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true)) }
            println("LIVE archived $id")
        }
        val result = runBlocking {
            live.connection.call(
                DaemonMethods.InitializeSession,
                InitializeSessionParams(
                    cwd = live.folder.path,
                    token = apiKey,
                    sessionId = id,
                    autonomyLevel = "off",
                    interactionMode = MODE_MISSION,
                    modelId = LIVE_MODEL,
                    reasoningEffort = "off",
                    title = title,
                    decompSessionType = ROLE_ORCHESTRATOR,
                    tags = listOf(SessionTag(MISSION_TAG, mapOf("role" to ROLE_ORCHESTRATOR, "missionId" to id))),
                ),
            )
        }
        assertEquals(MODE_MISSION, result.settings.interactionMode)
        return id
    }

    private fun setMission(live: LiveDaemon, id: String, settings: MissionSettings) {
        runBlocking { live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, missionSettings = settings)) }
    }

    /** The session's values, from the echo of an empty update on the desktop connection, which made the session. */
    private fun sessionValues(live: LiveDaemon, id: String, echoes: Echoes): MissionSettings {
        val asked = System.nanoTime()
        setMission(live, id, MissionSettings())
        compose.waitUntil(CHANGE_MS) { echoes.after(asked) != null }
        return echoes.after(asked)!!
    }

    private fun show(content: @Composable () -> Unit) {
        // The library's init provider does not run under Robolectric.
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme(dark = true) {
                Box(Modifier.width(400.dp).background(FactoryTheme.colors.page)) { content() }
            }
        }
        compose.waitForIdle()
    }

    private fun capture(live: LiveDaemon, name: String, lane: Int) {
        compose.waitForIdle()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        for (file in listOf(File(live.shots, "$name.png"), File(File(live.shots.parentFile, "frames"), "lane%02d-%d.png".format(lane, System.nanoTime())))) {
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        println("LIVE screenshot ${File(live.shots, "$name.png").absolutePath}")
    }

    private fun count(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    private sealed interface Fault {
        /** Answers the put back with an error itself, [times] times in a row. */
        data class Refuse(val times: Int) : Fault

        /** Drops the phone's socket instead of forwarding the put back, once. */
        data object Drop : Fault
    }

    /** A WebSocket relay from the phone to the daemon that applies [fault] to the put back after a load answer. */
    private class Proxy(private val upstreamUrl: String, private val fault: Fault) : AutoCloseable {
        private val server = MockWebServer()
        private val client = OkHttpClient()
        private val loads = ConcurrentHashMap.newKeySet<String>()

        @Volatile private var loadAnswered = false

        @Volatile var reads = 0
            private set

        @Volatile var putBacks = 0
            private set

        @Volatile var faults = 0
            private set

        @Volatile var sockets = 0
            private set

        val url: String get() = "ws://127.0.0.1:${server.port}"

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().webSocketUpgrade(Pipe()).build()
            }
            server.start()
        }

        private inner class Pipe : WebSocketListener() {
            @Volatile private var upstream: WebSocket? = null

            override fun onOpen(webSocket: WebSocket, response: Response) {
                sockets++
                upstream = client.newWebSocket(
                    Request.Builder().url(upstreamUrl).build(),
                    object : WebSocketListener() {
                        override fun onMessage(socket: WebSocket, text: String) {
                            val frame = Json.parseToJsonElement(text).jsonObject
                            if (frame["method"] == null && frame["id"]?.jsonPrimitive?.contentOrNull in loads) loadAnswered = true
                            webSocket.send(text)
                        }

                        override fun onClosing(socket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1001, null)
                        }

                        override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                            webSocket.close(1001, null)
                        }
                    },
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = Json.parseToJsonElement(text).jsonObject
                val method = frame["method"]?.jsonPrimitive?.contentOrNull
                val id = frame["id"]?.jsonPrimitive?.contentOrNull
                if (method == DaemonMethods.LoadSession.name && id != null) loads += id
                val settings = (frame["params"] as? JsonObject)?.get("missionSettings") as? JsonObject
                if (method == DaemonMethods.UpdateSessionSettings.name && settings != null) {
                    if (settings.isEmpty()) reads++
                    if (settings.isNotEmpty() && loadAnswered) {
                        putBacks++
                        when (fault) {
                            is Fault.Refuse -> if (faults < fault.times) {
                                faults++
                                webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id","error":{"code":-32603,"message":"Internal error"}}""")
                                return
                            }
                            Fault.Drop -> if (faults == 0) {
                                faults++
                                upstream?.close(1000, null)
                                webSocket.close(1001, null)
                                return
                            }
                        }
                    }
                }
                checkNotNull(upstream).send(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                upstream?.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                upstream?.close(1000, null)
            }
        }

        override fun close() {
            server.close()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    /** Every mission settings echo for one session, with when it arrived, from the moment this is made. */
    private class Echoes(scope: CoroutineScope, connection: DaemonConnection, private val sessionId: String) {
        private val seen = MutableStateFlow<List<Pair<Long, MissionSettings>>>(emptyList())

        init {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                connection.events.collect { event ->
                    if (event is SessionEvent.SettingsUpdated && event.sessionId == sessionId) {
                        val settings = event.settings.missionSettings ?: return@collect
                        val at = System.nanoTime()
                        seen.update { it + (at to settings) }
                    }
                }
            }
        }

        fun after(nanos: Long) = seen.value.firstOrNull { it.first >= nanos }?.second
    }

    private val url: String get() = System.getenv("LIVE_DAEMON")
    private val apiKey: String get() = System.getenv("FACTORY_API_KEY")

    private companion object {
        const val NOT_RESTORED = "Could not restore this mission's settings"
        const val LOAD_MS = 30_000L
        const val CHANGE_MS = 10_000L
        const val SETTLE_MS = 8_000L
    }
}

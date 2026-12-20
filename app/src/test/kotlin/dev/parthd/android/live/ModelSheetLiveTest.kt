package dev.parthd.android.live

import dev.parthd.android.MachineId

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyChild
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.NewSessionScreen
import dev.parthd.android.chat.groupModels
import dev.parthd.android.chat.matchesModel
import dev.parthd.android.chat.modelLabel
import dev.parthd.android.chat.modelRowLabel
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.ListModelsResult
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The model sheet's NEW badge, multipliers, and Legacy group against a real daemon, run with
 * `scripts/live-lanes.sh run <port> '*ModelSheetLiveTest*'`. Each lane checks the screen against the
 * daemon's raw `list_models` answer. No lane starts a turn, so no lane spends tokens.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class ModelSheetLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    /** Lane 1. With `LANE_BASELINE=trunk` it runs at trunk, where no row has a badge. */
    @Test
    fun theSheetMarksEveryNewModel() {
        val live = live()
        val raw = rawModels(live)
        val fresh = raw.filter { it.flag("isNew") }
        println("LIVE raw models=${raw.size} isNew=${fresh.map { it.text("id") }}")
        assertTrue("the daemon marks no model new, so the lane would prove nothing", fresh.isNotEmpty())
        val chat = live.chat(live.newSession("anDroid live models sheet").sessionId)
        show { ChatScreen(chat, "Live models", onBack = {}) }
        openSheet(chat)
        fresh.forEach { compose.onNode(row(it.text("displayName")!!)).assertExists() }
        val badges = compose.onAllNodes(hasText("NEW") and inSheet, useUnmergedTree = true).fetchSemanticsNodes().size
        println("LIVE NEW badges=$badges")
        val first = fresh.first().text("displayName")!!
        scrollTo(row(first))
        shot(live, "models-sheet")
        if (System.getenv("LANE_BASELINE") == "trunk") {
            assertEquals(0, badges)
            return
        }
        assertEquals(fresh.size, badges)
        fresh.forEach { compose.onNode(row(it.text("displayName")!!) and hasText("NEW")).assertExists() }
    }

    @Test
    fun tenRowsReadTheirMultiplierAndPromotion() {
        val live = live()
        val priced = rawModels(live).filter { it.text("kind") != "router" && !it.flag("isCustom") && it["tokenMultiplier"] != null }
        val picked = (priced.filter { it.text("promoLabel") != null } + priced.filter { it.text("promoLabel") == null }).take(10)
        val chat = live.chat(live.newSession("anDroid live models multipliers").sessionId)
        show { ChatScreen(chat, "Live models", onBack = {}) }
        openSheet(chat)
        expandLegacy()
        picked.forEach { model ->
            val expected = multiplier(model)
            println("LIVE row ${model.text("id")} tokenMultiplier=${model["tokenMultiplier"]} promoLabel=${model.text("promoLabel")} expects '$expected'")
            compose.onNode(row(model.text("displayName")!!) and hasText(expected)).assertExists()
        }
        assertEquals(10, picked.size)
        scrollTo(row(picked.first().text("displayName")!!))
        shot(live, "models-multipliers")
    }

    @Test
    fun theLegacyGroupListsExactlyTheReplacedModels() {
        val live = live()
        val models = decoded(live)
        val groups = groupModels(models)
        val legacy = groups.legacy.map { it.displayName?.value ?: it.id }
        println("LIVE legacy=${groups.legacy.map { it.id }}")
        val chat = live.chat(live.newSession("anDroid live models legacy").sessionId)
        show { ChatScreen(chat, "Live models", onBack = {}) }
        openSheet(chat)
        assertEquals(0, compose.onAllNodes(row(legacy.first())).fetchSemanticsNodes().size)
        scrollTo(hasText("Show legacy models (${legacy.size})"))
        shot(live, "models-legacy-collapsed")
        compose.onNode(hasText("Show legacy models (${legacy.size})")).performClick()
        compose.waitForIdle()
        val header = compose.onNode(hasText("Legacy") and inSheet, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y
        legacy.forEach { name -> assertTrue("$name sits below the Legacy header", top(row(name)) > header) }
        val current = (groups.top + groups.providers.flatMap { it.second }).map(::modelRowLabel)
        current.forEach { name -> assertTrue("$name sits above the Legacy header", top(row(name)) < header) }
        scrollTo(hasText("Hide legacy models"))
        shot(live, "models-legacy")
    }

    @Test
    fun pickingALegacyModelNamesItsReplacement() {
        val live = live()
        val models = decoded(live)
        val replacement = groupModels(models).replacements.getValue(LEGACY_ID)
        assertEquals(REPLACEMENT_ID, replacement.id)
        val chat = live.chat(live.newSession("anDroid live models dialog").sessionId)
        show { ChatScreen(chat, "Live models", onBack = {}) }
        openSheet(chat)
        pickLegacy()
        compose.onNode(hasText("This model is no longer the latest version")).assertExists()
        compose.onNode(hasText("${short(models, LEGACY_ID)} has been superseded by a newer version. You can keep using it, or switch now to get the latest improvements.")).assertExists()
        compose.onNode(hasText("Switch to latest (${short(models, REPLACEMENT_ID)})")).assertExists()
        compose.onNode(hasText("Keep using legacy")).assertExists()
        shot(live, "models-legacy-dialog")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(hasText("This model is no longer the latest version")).fetchSemanticsNodes().size)
        sheet().assertExists()
        assertEquals(LIVE_MODEL, chat.state.value.settings?.modelId)
    }

    @Test
    fun switchingToTheLatestSendsTheReplacement() {
        val live = live()
        val models = decoded(live)
        val id = live.newSession("anDroid live models switch").sessionId
        val chat = live.chat(id)
        show { ChatScreen(chat, "Live models", onBack = {}) }
        openSheet(chat)
        pickLegacy()
        shot(live, "models-switch-dialog")
        compose.onNode(hasText("Switch to latest (${short(models, REPLACEMENT_ID)})")).performClick()
        compose.waitUntil(LOAD_MS) { chat.state.value.settings?.modelId == REPLACEMENT_ID }
        val stored = waitForDaemonModel(live, id, REPLACEMENT_ID)
        println("LIVE switch daemon modelId=$stored")
        compose.onNode(hasContentDescription("Model: ${short(models, REPLACEMENT_ID)}")).assertExists()
        shot(live, "models-switch")
    }

    @Test
    fun aKeptLegacyModelIsPickedWithoutAskingAgain() {
        val live = live()
        cleanups += restoreSettings(live)
        val models = decoded(live)
        val before = overrides(live)
        println("LIVE keep overrides before=$before")
        assertTrue("$LEGACY_ID is already kept, so the lane would prove nothing", LEGACY_ID !in before)
        val refused = runCatching {
            live.raw("daemon.update_session_defaults", buildJsonObject { put("acknowledgeLegacyModelId", REPLACEMENT_ID) })
        }.exceptionOrNull()
        println("LIVE keep refusal for $REPLACEMENT_ID: ${refused?.message}")
        // The daemon throws "Model is not legacy" before it writes, and answers with its generic save error.
        assertTrue("the daemon kept $REPLACEMENT_ID, which is not legacy", refused?.message?.contains("Session defaults could not be saved") == true)
        assertEquals(before, overrides(live))
        val id = live.newSession("anDroid live models keep").sessionId
        val chat = live.chat(id)
        show { ChatScreen(chat, "Live models", onBack = {}) }
        openSheet(chat)
        pickLegacy()
        shot(live, "models-keep-dialog")
        compose.onNode(hasText("Keep using legacy")).performClick()
        compose.waitUntil(LOAD_MS) { chat.state.value.settings?.modelId == LEGACY_ID }
        waitForDaemonModel(live, id, LEGACY_ID)
        val kept = waitFor("the daemon to keep $LEGACY_ID") { overrides(live).takeIf { LEGACY_ID in it } }
        println("LIVE keep overrides after=$kept")

        openSheet(chat)
        // The sheet opens scrolled to the current legacy model, which leaves this row out of view.
        scrollTo(row(short(models, OTHER_ID)))
        compose.onNode(row(short(models, OTHER_ID))).performClick()
        compose.waitUntil(LOAD_MS) { chat.state.value.settings?.modelId == OTHER_ID }
        openSheet(chat)
        pickLegacy()
        assertEquals(0, compose.onAllNodes(hasText("This model is no longer the latest version")).fetchSemanticsNodes().size)
        compose.waitUntil(LOAD_MS) { chat.state.value.settings?.modelId == LEGACY_ID }
        waitForDaemonModel(live, id, LEGACY_ID)
        compose.onNode(hasContentDescription("Model: ${short(models, LEGACY_ID)}")).assertExists()
        shot(live, "models-keep")
    }

    @Test
    fun searchStillFindsLegacyModels() {
        val live = live()
        val models = decoded(live)
        val groups = groupModels(models)
        val expected = groups.legacy.filter { matchesModel("opus", it) }.map { it.displayName?.value ?: it.id }
        println("LIVE search opus expects legacy=$expected")
        assertTrue(expected.isNotEmpty())
        val chat = live.chat(live.newSession("anDroid live models search").sessionId)
        show { ChatScreen(chat, "Live models", onBack = {}) }
        openSheet(chat)
        compose.onNode(hasSetTextAction() and inSheet).performTextInput("opus")
        compose.waitForIdle()
        expected.forEach { compose.onNode(row(it)).assertExists() }
        compose.onNode(row(short(models, REPLACEMENT_ID))).assertExists()
        assertEquals(0, compose.onAllNodes(hasText("Legacy") and inSheet, useUnmergedTree = true).fetchSemanticsNodes().size)
        shot(live, "models-search")
    }

    @Test
    fun newSessionShowsTheSameBadgesAndLegacyGroup() {
        val live = live()
        val models = decoded(live)
        val groups = groupModels(models)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cleanups += { scope.cancel() }
        val sessions = ChatSessions(scope, live.connections, live.credentials, live.broker)
        val machine = MachineUi(Machine(LIVE_MACHINE, "Live", Kind.BYOM, "", "", listOf(live.folder.path), null, ConnectionMode.RELAY), MachineStatus.Online)
        show {
            val defaults by sessions.defaults.collectAsState()
            val kept by sessions.legacy.byMachine.collectAsState()
            NewSessionScreen(
                machines = listOf(machine),
                folders = { it.machine.repoDirs },
                defaults = { defaults[MachineId(it)] },
                onLoadDefaults = sessions::loadDefaults,
                turn = null,
                onStart = { _, _, _, _, _ -> error("the lane starts no session") },
                legacyOverrides = { kept[MachineId(it)] },
                onKeepLegacy = sessions::keepLegacy,
            )
        }
        compose.waitUntil(LOAD_MS) { sessions.defaults.value[MachineId(LIVE_MACHINE)] != null }
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Model: ", substring = true)).performClick()
        compose.waitForIdle()
        val badges = compose.onAllNodes(hasText("NEW") and inSheet, useUnmergedTree = true).fetchSemanticsNodes().size
        val fresh = models.filter { it.isNew }
        println("LIVE new session NEW badges=$badges isNew=${fresh.map { it.id }} legacy=${groups.legacy.size}")
        assertEquals(fresh.size, badges)
        fresh.forEach { compose.onNode(row(it.displayName?.value ?: it.id) and hasText("NEW")).assertExists() }
        compose.onNode(hasText("Legacy") and inSheet, useUnmergedTree = true).assertExists()
        scrollTo(hasText("Show legacy models (${groups.legacy.size})"))
        shot(live, "models-new-session")
    }

    @Test
    fun aLegacyCurrentModelOpensItsGroupAndShowsMarked() {
        val live = live()
        val models = decoded(live)
        val id = live.newSession("anDroid live models current legacy").sessionId
        runBlocking { live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, modelId = LEGACY_ID)) }
        val chat = live.chat(id)
        show { ChatScreen(chat, "Live models", onBack = {}) }
        compose.waitUntil(LOAD_MS) { chat.state.value.settings?.modelId == LEGACY_ID }
        openSheet(chat)
        compose.waitForIdle()
        compose.onNode(hasText("Hide legacy models")).assertExists()
        compose.onNode(row(short(models, LEGACY_ID)) and isSelected()).assertIsDisplayed()
        shot(live, "models-current-legacy")
    }

    @Test
    fun theBadgeAndMultiplierReadClearlyInTheLightTheme() {
        val live = live()
        val argon = rawModels(live).firstOrNull { it.flag("isNew") && it.text("promoLabel") != null } ?: rawModels(live).first { it.flag("isNew") }
        val name = argon.text("displayName")!!
        val chat = live.chat(live.newSession("anDroid live models light").sessionId)
        show(dark = false) { ChatScreen(chat, "Live models", onBack = {}) }
        openSheet(chat)
        scrollTo(row(name))
        // The scroll leaves the row on the window's bottom edge, so this brings it fully into view.
        list().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 400f) }
        shot(live, "models-light")
        // In the unmerged tree a row's texts are its children, not its own.
        val inRow = hasParent(hasClickAction() and hasAnyChild(hasText(name)))
        val badge = contrast(compose.onNode(hasText("NEW") and inRow, useUnmergedTree = true))
        val price = contrast(compose.onNode(hasText(multiplier(argon)) and inRow, useUnmergedTree = true))
        val label = contrast(compose.onNode(hasText(name) and inRow, useUnmergedTree = true))
        println("LIVE light contrast badge=%.2f multiplier=%.2f name=%.2f".format(badge, price, label))
        assertTrue("NEW reads at $badge:1", badge >= 4.5)
        assertTrue("the multiplier reads at $price:1", price >= 4.5)
    }

    /** The composer at a 360dp phone's width: every control on one row, and each setting one sheet away. */
    @Test
    fun theSettingsChipReachesEverySettingFromOneRow() {
        val live = live()
        val id = live.newSession("anDroid live composer settings").sessionId
        val chat = live.chat(id)
        show(width = PHONE) { ChatScreen(chat, "Live composer", onBack = {}) }
        compose.waitUntil(LOAD_MS) {
            chat.status.value == ChatStatus.Ready && chat.state.value.settings != null && chat.models.value.isNotEmpty() && chat.skills.value != null
        }
        compose.waitForIdle()
        val settings = chat.state.value.settings!!
        val name = modelLabel(settings.modelId, chat.models.value)
        println("LIVE composer model=${settings.modelId} mode=${settings.interactionMode} autonomy=${settings.autonomyLevel} mcp=${chat.state.value.mcpServers?.size} skills=${chat.skills.value?.size}")
        val row = listOf(hasContentDescription("Attach file"), hasContentDescription("Model: $name"), hasContentDescription("Session settings", substring = true), hasContentDescription("Send"))
            .map { compose.onNode(it).fetchSemanticsNode().boundsInRoot }
        println("LIVE composer row=$row")
        val centers = row.map { it.center.y }
        assertTrue("the controls wrap: $row", centers.all { abs(it - centers.first()) < 1f })
        row.zipWithNext().forEach { (a, b) -> assertTrue("the controls overlap: $row", a.right <= b.left + 1f) }
        assertTrue("Send is cut off: $row", row.last().right <= PHONE.value * compose.density.density)
        shot(live, "composer-row")

        openSettings()
        compose.onNode(hasText("Skills") and hasClickAction()).assertExists()
        if (chat.state.value.mcpServers != null) compose.onNode(hasText("MCP") and hasClickAction()).assertExists()
        shot(live, "composer-settings-sheet")
        compose.onNode(hasText("Mode") and hasClickAction()).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Spec Mode") and hasClickAction()).performClick()
        compose.waitUntil(LOAD_MS) { chat.state.value.settings?.interactionMode == "spec" }
        val stored = waitFor("the daemon to report spec mode") {
            live.raw("daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })
                .getValue("settings").jsonObject["interactionMode"]?.jsonPrimitive?.contentOrNull?.takeIf { it == "spec" }
        }
        println("LIVE composer daemon interactionMode=$stored")
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Session settings", substring = true) and hasText("Spec")).assertExists()
        shot(live, "composer-spec")

        openSettings()
        compose.onNode(hasText("Skills") and hasClickAction()).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Browse and explore available skills")).assertExists()
        shot(live, "composer-skills")
    }

    private val apiKey: String get() = System.getenv("FACTORY_API_KEY")

    private fun openSettings() {
        compose.onNode(hasContentDescription("Session settings", substring = true)).performClick()
        compose.waitUntil(LOAD_MS) { compose.onAllNodes(hasText("SESSION SETTINGS")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun show(dark: Boolean = true, width: Dp = 400.dp, content: @Composable () -> Unit) {
        // The library's init provider does not run under Robolectric.
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme(dark = dark) {
                Box(Modifier.width(width).background(FactoryTheme.colors.page)) { content() }
            }
        }
        compose.waitForIdle()
    }

    private fun shot(live: LiveDaemon, name: String): File {
        compose.waitForIdle()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        live.shots.mkdirs()
        return File(live.shots, "$name.png").also { file ->
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            println("LIVE screenshot ${file.absolutePath}")
        }
    }

    private fun openSheet(chat: ChatController) {
        compose.waitUntil(LOAD_MS) {
            chat.status.value == ChatStatus.Ready && chat.state.value.settings != null && chat.models.value.isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Model: ", substring = true)).performClick()
        compose.waitUntil(LOAD_MS) { compose.onAllNodes(hasText("Search Models") and inSheet, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    /**
     * The sheet is the clickable container that holds the pinned "MODEL" header. The merged tree folds
     * the header into it and the unmerged tree keeps it below, so this matches it in either tree.
     */
    private val sheetNode: SemanticsMatcher get() = hasClickAction() and (hasText("Search Models") or hasAnyDescendant(hasText("Search Models")))

    private val inSheet: SemanticsMatcher get() = hasAnyAncestor(sheetNode)

    private fun sheet(): SemanticsNodeInteraction = compose.onNode(sheetNode)

    /** The rows' own scrolling list, under the pinned header. The merged tree folds it into the sheet. */
    private fun list(): SemanticsNodeInteraction = compose.onNode(hasScrollAction() and inSheet and hasAnyDescendant(hasClickAction()), useUnmergedTree = true)

    /**
     * Scrolls the list until [matcher]'s node is in view. The merged tree would measure the view from
     * the whole sheet, header included, so this scrolls the same node in the unmerged tree instead.
     */
    private fun scrollTo(matcher: SemanticsMatcher) {
        val id = compose.onNode(matcher).fetchSemanticsNode().id
        compose.onNode(SemanticsMatcher("node $id") { it.id == id }, useUnmergedTree = true).performScrollTo()
        compose.waitForIdle()
    }

    private fun row(name: String) = hasClickAction() and hasText(name) and inSheet

    /** Unclipped, since the sheet clips a row scrolled out of view to its own edge. */
    private fun top(matcher: SemanticsMatcher) = compose.onNode(matcher).fetchSemanticsNode().positionInRoot.y

    private fun expandLegacy() {
        val toggle = hasText("Show legacy models", substring = true)
        scrollTo(toggle)
        compose.onNode(toggle).performClick()
        compose.waitForIdle()
    }

    private fun pickLegacy() {
        val models = decoded(opened!!)
        if (compose.onAllNodes(hasText("Hide legacy models")).fetchSemanticsNodes().isEmpty()) expandLegacy()
        val target = row(short(models, LEGACY_ID))
        scrollTo(target)
        compose.onNode(target).performClick()
        compose.waitForIdle()
    }

    private fun short(models: List<ModelInfo>, id: String) = models.first { it.id == id }.let { (it.shortDisplayName ?: it.displayName)?.value ?: it.id }

    private fun rawModels(live: LiveDaemon): List<JsonObject> =
        live.raw("daemon.list_models", JsonObject(emptyMap())).getValue("models").jsonArray.map { it.jsonObject }.filterNot { it.flag("disabled") }

    private fun decoded(live: LiveDaemon): List<ModelInfo> =
        FrameCodec.json.decodeFromJsonElement(ListModelsResult.serializer(), live.raw("daemon.list_models", JsonObject(emptyMap()))).models.filterNot { it.disabled }

    private fun JsonObject.flag(key: String) = this[key]?.jsonPrimitive?.booleanOrNull == true

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    /** Desktop's row text, `${tokenMultiplier}x` then the promotion, with JavaScript's number printing. */
    private fun multiplier(model: JsonObject): String {
        val value = model.getValue("tokenMultiplier").jsonPrimitive.doubleOrNull!!
        val number = if (value == floor(value)) value.toLong().toString() else value.toString()
        return listOfNotNull("${number}x", model.text("promoLabel")).joinToString(" ")
    }

    private fun overrides(live: LiveDaemon): List<String> =
        live.raw("daemon.get_default_settings", JsonObject(emptyMap()))["legacyModelOverrides"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    private fun waitForDaemonModel(live: LiveDaemon, id: String, modelId: String): String = waitFor("the daemon to report $modelId") {
        live.raw("daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })
            .getValue("settings").jsonObject["modelId"]?.jsonPrimitive?.contentOrNull?.takeIf { it == modelId }
    }

    private fun <T : Any> waitFor(what: String, probe: () -> T?): T {
        val deadline = System.nanoTime() + LOAD_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            probe()?.let { return it }
            Thread.sleep(500)
        }
        error("Timed out waiting for $what")
    }

    /**
     * Keep using legacy writes the user's real settings, so this puts back the bytes of each file it
     * may touch and then checks the daemon no longer reports the kept model.
     */
    private fun restoreSettings(live: LiveDaemon): () -> Unit {
        val home = File(live.daemonHome, ".factory")
        val files = listOf(File(home, "settings.json"), File(home, "settings.local.json"))
        val before = files.associateWith { file -> file.takeIf { it.exists() }?.readBytes() }
        return {
            before.forEach { (file, bytes) ->
                val now = file.takeIf { it.exists() }?.readBytes()
                if (!(now contentEquals bytes)) {
                    println("LIVE restoring ${file.path} (${now?.size ?: 0} bytes back to ${bytes?.size ?: 0})")
                    if (bytes == null) file.delete() else file.writeBytes(bytes)
                }
            }
            val left = overrides(live)
            check(LEGACY_ID !in left) { "the daemon still keeps $LEGACY_ID after the settings were restored: $left" }
        }
    }

    /** The WCAG contrast ratio between [node]'s most common color, its background, and the color furthest from it. */
    private fun contrast(node: SemanticsNodeInteraction): Double {
        val bitmap = node.captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
        val background = pixels.toList().groupingBy { it }.eachCount().maxBy { it.value }.key
        val ink = pixels.maxBy { abs(luminance(it) - luminance(background)) }
        val (a, b) = luminance(background) to luminance(ink)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    private fun luminance(color: Int): Double {
        fun channel(value: Int) = (value / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * channel(color shr 16 and 0xFF) + 0.7152 * channel(color shr 8 and 0xFF) + 0.0722 * channel(color and 0xFF)
    }

    private companion object {
        const val LEGACY_ID = "claude-opus-5"
        const val REPLACEMENT_ID = "claude-opus-5-5"
        const val OTHER_ID = "claude-sonnet-5-5"
        const val LOAD_MS = 30_000L
        val PHONE = 360.dp
    }
}

package dev.parthd.android.lint

import com.android.tools.lint.checks.infrastructure.LintDetectorTest.kotlin
import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.checks.infrastructure.TestFiles.base64gzip
import com.android.tools.lint.checks.infrastructure.TestFiles.bytes
import com.android.tools.lint.checks.infrastructure.TestFiles.jar
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import org.junit.Test
import java.io.File
import java.util.jar.JarFile

class EntityKeyDetectorTest {

    // Compiled with the Compose compiler so SaveableStateProvider has the real binary signature
    // (Object, Function2, Composer, int) and no LocalVariableTable/MethodParameters.
    private val saveableStateHolderJar: TestFile = jar(
        "libs/runtime-saveable-stub.jar",
        base64gzip(
            "androidx/compose/runtime/saveable/SaveableStateHolder.class",
            """
            H4sIAAAAAAAAA5VSTW/TQBB9ayfORym4gZY2LZ9taZEoDkGIQwAJIVU1hLYi
            ohLqAW2STeTEWSPvJmpvufMnKn4GBxTBjQu/hT+AGDsJpYWWItkz4/GbtzNv
            9uuPj58APMYqwwMu62Hg1fecWtB5FyjhhF2pvY5wFO8JXvWFUxkFFc212Aj8
            ughTYAx2i/e443PZdLaqLVHTKZgM00fg22HQ86iA4c1q+Ti+VG4H2vek0+p1
            nEZX1rQXSOWsj6JiqXxic8+G32HJvb3DcPD/3I/WzkC+9hutK7VoUm7M+1p6
            uvTkzC0u/wsYSVZiuH8yzqMOQsn9X0O8EPsvheZUZbbFvvk9f9BnmFCah3qr
            0VBCm7Tl9wwZIeuHiW8Mi+UgbDotoash90gVLmVA24oV2gz0Ztf3iXTpNBRB
            Rh1PjRWJeqnzuB+j04uOMiKTiAwYWDsK6N4Ye14UFSiq32N4O+gvZI1ZI2vY
            g36WHsOmOG0Mc/QO+unG7KBfNArs+R3byBsFs2jZCfKsOGUn85O5RI5yBevz
            B8tIpzZWqmSj2E5/6VtmdEyR4eHJwp5202kY6j1VC0h8qRly42nHSygQYuYv
            hXfbhM5UvKbkuhsKhvlXw+Nc2fOUR+Cnh3qS2Mf/bvOQdwRt/AgsWwm6YU2s
            ez4xzo1qdv7gs2hoJBALn2BIwoKJxWgjSGGJ/BxFafIZymddTOCci0mcd3EB
            y5SeTtDQdry2oZ2KuQzciu1NrJBfp3yOuC/uwnRxycW0ixlcdjGLORd5zO+C
            KSzgyi4yClcVrikkY5tVuK5wQyGtYP0EAMporI4EAAA=
            """,
        ),
    )

    // Kept as source because EntityKeyDetector inspects project-package wrapper bodies to see in-place lambda calls.
    private val uiStubs: TestFile = kotlin(
        """
        package dev.parthd.android.ui

        import androidx.compose.runtime.Composable

        object Modifier {
            fun fillMaxWidth(): Modifier = this
            fun padding(all: Int = 0, start: Int = 0, end: Int = 0, bottom: Int = 0): Modifier = this
            fun focusRequester(requester: Any): Modifier = this
            fun onPreviewKeyEvent(block: (KeyEvent) -> Boolean): Modifier = this
            fun focusable(): Modifier = this
            fun weight(weight: Float): Modifier = this
        }

        val Int.dp: Int get() = this

        object Arrangement {
            fun spacedBy(space: Int): Any = space
        }

        object Role {
            val Button: Any = Any()
        }

        enum class KeyEventType { KeyDown, KeyUp }
        enum class Key { DirectionUp, DirectionDown, Enter, NumPadEnter }
        class KeyEvent(val type: KeyEventType, val key: Key)

        @Composable
        fun Column(
            modifier: Modifier = Modifier,
            verticalArrangement: Any = Any(),
            content: @Composable () -> Unit,
        ) {
            content()
        }

        @Composable
        fun BasicText(text: String, modifier: Modifier = Modifier, style: Any = Any()) {}

        @Composable
        fun LaunchedEffect(key1: Any?, block: () -> Unit) {}
        """,
    ).indented()

    private fun check(vararg files: TestFile) = lint()
        .allowMissingSdk()
        .issues(EntityKeyDetector.ISSUE)
        .files(precompiledStubsJar, saveableStateHolderJar, *files)
        .run()

    private companion object {
        val precompiledStubsJar: TestFile by lazy {
            val path = checkNotNull(System.getProperty("lint.test.stubs.jar")) {
                "lint.test.stubs.jar system property is not set"
            }
            val entries = mutableListOf<TestFile>()
            JarFile(File(path)).use { jf ->
                val it = jf.entries()
                while (it.hasMoreElements()) {
                    val entry = it.nextElement()
                    if (!entry.isDirectory && (entry.name.endsWith(".class") || entry.name.endsWith(".kotlin_module"))) {
                        entries += bytes(entry.name, jf.getInputStream(entry).use { s -> s.readBytes() })
                    }
                }
            }
            jar("libs/lint-test-stubs.jar", *entries.toTypedArray())
        }
    }

    @Test
    fun flagsAskUserPromptParentOf89ea6403() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.text.input.TextFieldState
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.SnapshotStateMap
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.mutableStateMapOf
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.saveable.Saver
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.protocol.AskUserAnswer
                import dev.parthd.protocol.AskUserRequest

                val PickedAnswersSaver: Saver<SnapshotStateMap<Int, Set<String>>, Any> = error("stub")
                val TypedAnswersSaver: Saver<Map<Int, TextFieldState>, Any> = error("stub")
                val CommittedAnswersSaver: Saver<SnapshotStateMap<Int, String>, Any> = error("stub")

                @Composable
                internal fun AskUserPrompt(
                    request: AskUserRequest,
                    online: Boolean,
                    onCancel: () -> Unit,
                    onAnswer: (AskUserAnswer) -> Unit,
                ) {
                    val questions = request.questions
                    var current by rememberSaveable(request.requestId) { mutableIntStateOf(0) }
                    val picked = rememberSaveable(request.requestId, saver = PickedAnswersSaver) { mutableStateMapOf() }
                    val typed = rememberSaveable(request.requestId, saver = TypedAnswersSaver) { questions.associate { it.index to TextFieldState() } }
                    val answers = rememberSaveable(request.requestId, saver = CommittedAnswersSaver) { mutableStateMapOf() }
                    var sent by remember(request.requestId) { mutableStateOf(false) }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:29: Error: rememberSaveable(request.requestId) only resets while composed; SaveableStateHolder and Activity restore ignore positional inputs and leak prior state. Wrap it in key(request.requestId) { ... } instead. [UnkeyedEntityState]
                var current by rememberSaveable(request.requestId) { mutableIntStateOf(0) }
                               ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:30: Error: rememberSaveable(request.requestId) only resets while composed; SaveableStateHolder and Activity restore ignore positional inputs and leak prior state. Wrap it in key(request.requestId) { ... } instead. [UnkeyedEntityState]
                val picked = rememberSaveable(request.requestId, saver = PickedAnswersSaver) { mutableStateMapOf() }
                             ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:31: Error: rememberSaveable(request.requestId) only resets while composed; SaveableStateHolder and Activity restore ignore positional inputs and leak prior state. Wrap it in key(request.requestId) { ... } instead. [UnkeyedEntityState]
                val typed = rememberSaveable(request.requestId, saver = TypedAnswersSaver) { questions.associate { it.index to TextFieldState() } }
                            ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:32: Error: rememberSaveable(request.requestId) only resets while composed; SaveableStateHolder and Activity restore ignore positional inputs and leak prior state. Wrap it in key(request.requestId) { ... } instead. [UnkeyedEntityState]
                val answers = rememberSaveable(request.requestId, saver = CommittedAnswersSaver) { mutableStateMapOf() }
                              ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:33: Error: remember(request.requestId) resets only this variable and leaves sibling or child composable state behind on entity switch. Wrap the entity body in key(request.requestId) { ... } instead. [UnkeyedEntityState]
                var sent by remember(request.requestId) { mutableStateOf(false) }
                            ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            5 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsAskUserPromptFixedIn89ea6403() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.text.input.TextFieldState
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.SnapshotStateMap
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.mutableStateMapOf
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.saveable.Saver
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.protocol.AskUserAnswer
                import dev.parthd.protocol.AskUserRequest

                val PickedAnswersSaver: Saver<SnapshotStateMap<Int, Set<String>>, Any> = error("stub")
                val TypedAnswersSaver: Saver<Map<Int, TextFieldState>, Any> = error("stub")
                val CommittedAnswersSaver: Saver<SnapshotStateMap<Int, String>, Any> = error("stub")

                @Composable
                internal fun AskUserPrompt(
                    request: AskUserRequest,
                    online: Boolean,
                    onCancel: () -> Unit,
                    onAnswer: (AskUserAnswer) -> Unit,
                ) {
                    key(request.requestId) { AskUserQuestions(request, online, onCancel, onAnswer) }
                }

                @Composable
                private fun AskUserQuestions(
                    request: AskUserRequest,
                    online: Boolean,
                    onCancel: () -> Unit,
                    onAnswer: (AskUserAnswer) -> Unit,
                ) {
                    val questions = request.questions
                    var current by rememberSaveable { mutableIntStateOf(0) }
                    val picked = rememberSaveable(saver = PickedAnswersSaver) { mutableStateMapOf() }
                    val typed = rememberSaveable(saver = TypedAnswersSaver) { questions.associate { it.index to TextFieldState() } }
                    val answers = rememberSaveable(saver = CommittedAnswersSaver) { mutableStateMapOf() }
                    var sent by remember { mutableStateOf(false) }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsGeneralScreenParentOf65c8eae9AndIntermediatePositionalInput() {
        check(
            kotlin(
                """
                package dev.parthd.android.settings

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.model.DefaultField
                import dev.parthd.android.model.MachineUi

                @Composable
                internal fun GeneralScreenUnkeyed(machines: List<MachineUi>, online: Set<String>) {
                    var picked by rememberSaveable { mutableStateOf<String?>(null) }
                    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()
                    val machineId = machine?.machine?.id
                    var open by rememberSaveable { mutableStateOf<DefaultField?>(null) }
                }

                @Composable
                internal fun GeneralScreenPositional(machines: List<MachineUi>, online: Set<String>) {
                    var picked by rememberSaveable { mutableStateOf<String?>(null) }
                    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()
                    val machineId = machine?.machine?.id
                    var open by rememberSaveable(machineId) { mutableStateOf<DefaultField?>(null) }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/settings/test.kt:16: Error: rememberSaveable holds state while machineId is in scope without key(machineId). Wrap it in key(machineId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var open by rememberSaveable { mutableStateOf<DefaultField?>(null) }
                            ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/settings/test.kt:24: Error: rememberSaveable(machineId) only resets while composed; SaveableStateHolder and Activity restore ignore positional inputs and leak prior state. Wrap it in key(machineId) { ... } instead. [UnkeyedEntityState]
                var open by rememberSaveable(machineId) { mutableStateOf<DefaultField?>(null) }
                            ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsGeneralScreenKeyedByMachineId() {
        check(
            kotlin(
                """
                package dev.parthd.android.settings

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.model.DefaultField
                import dev.parthd.android.model.MachineUi

                @Composable
                internal fun GeneralScreen(machines: List<MachineUi>, online: Set<String>) {
                    var picked by rememberSaveable { mutableStateOf<String?>(null) }
                    val machine = machines.firstOrNull { it.machine.id == picked } ?: machines.firstOrNull()
                    val machineId = machine?.machine?.id
                    key(machineId) {
                        var open by rememberSaveable { mutableStateOf<DefaultField?>(null) }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsPermissionPromptParentOfF52f1c8AndAcceptsFixed() {
        check(
            uiStubs,
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.setValue
                import dev.parthd.android.model.FocusRequester
                import dev.parthd.android.ui.Arrangement
                import dev.parthd.android.ui.BasicText
                import dev.parthd.android.ui.Column
                import dev.parthd.android.ui.Key
                import dev.parthd.android.ui.KeyEventType
                import dev.parthd.android.ui.LaunchedEffect
                import dev.parthd.android.ui.Modifier
                import dev.parthd.android.ui.Role
                import dev.parthd.android.ui.dp
                import dev.parthd.protocol.PermissionAnswer
                import dev.parthd.protocol.PermissionOption
                import dev.parthd.protocol.PermissionRequest

                private fun answerableOptions(request: PermissionRequest): List<PermissionOption> = request.options
                @Composable private fun SegmentDivider() {}
                @Composable private fun OfflineNote() {}
                @Composable private fun OptionRow(number: Int, highlighted: Boolean, enabled: Boolean, role: Any, onClick: () -> Unit, content: @Composable () -> Unit) { content() }

                @Composable
                internal fun PermissionPromptBefore(request: PermissionRequest, position: Int, total: Int, online: Boolean, onAnswer: (PermissionAnswer) -> Unit) {
                    var sent by remember(request.requestId) { mutableStateOf(false) }
                    Column(Modifier.fillMaxWidth()) {
                        SegmentDivider()
                        if (!online) OfflineNote()
                        val options = answerableOptions(request)
                        PermissionOptions(options, enabled = online && !sent) { option ->
                            sent = true
                            onAnswer(PermissionAnswer(option.value))
                        }
                    }
                }

                @Composable
                internal fun PermissionPromptKeyedSentOnly(request: PermissionRequest, position: Int, total: Int, online: Boolean, onAnswer: (PermissionAnswer) -> Unit) {
                    var sent by key(request.requestId) { remember { mutableStateOf(false) } }
                    Column(Modifier.fillMaxWidth()) {
                        SegmentDivider()
                        if (!online) OfflineNote()
                        val options = answerableOptions(request)
                        PermissionOptions(options, enabled = online && !sent) { option ->
                            sent = true
                            onAnswer(PermissionAnswer(option.value))
                        }
                    }
                }

                @Composable
                internal fun PermissionPromptFixed(request: PermissionRequest, position: Int, total: Int, online: Boolean, onAnswer: (PermissionAnswer) -> Unit) {
                    key(request.requestId) {
                        var sent by remember { mutableStateOf(false) }
                        Column(Modifier.fillMaxWidth()) {
                            SegmentDivider()
                            if (!online) OfflineNote()
                            val options = answerableOptions(request)
                            PermissionOptions(options, enabled = online && !sent) { option ->
                                if (!sent) {
                                    sent = true
                                    onAnswer(PermissionAnswer(option.value))
                                }
                            }
                        }
                    }
                }

                @Composable
                private fun PermissionOptions(options: List<PermissionOption>, enabled: Boolean, onSelect: (PermissionOption) -> Unit) {
                    var highlight by remember(options) { mutableIntStateOf(0) }
                    val focus = remember { FocusRequester() }
                    LaunchedEffect(focus) { focus.requestFocus() }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .focusRequester(focus)
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown || !enabled) return@onPreviewKeyEvent false
                                when (event.key) {
                                    Key.DirectionUp -> highlight = (highlight - 1).coerceAtLeast(0)
                                    Key.DirectionDown -> highlight = (highlight + 1).coerceAtMost(options.lastIndex)
                                    Key.Enter, Key.NumPadEnter -> onSelect(options[highlight])
                                    else -> return@onPreviewKeyEvent false
                                }
                                true
                            }
                            .focusable()
                            .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        options.forEachIndexed { index, option ->
                            OptionRow(index + 1, index == highlight, enabled, Role.Button, onClick = { onSelect(option) }) {
                                BasicText(option.label, Modifier.weight(1f))
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:31: Error: remember(request.requestId) resets only this variable and leaves sibling or child composable state behind on entity switch. Wrap the entity body in key(request.requestId) { ... } instead. [UnkeyedEntityState]
                var sent by remember(request.requestId) { mutableStateOf(false) }
                            ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:36: Error: PermissionOptions holds state (remember) while request.requestId is in scope without key(request.requestId). Wrap it in key(request.requestId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                    PermissionOptions(options, enabled = online && !sent) { option ->
                    ^
            src/dev/parthd/android/chat/test.kt:50: Error: PermissionOptions holds state (remember) while request.requestId is in scope without key(request.requestId). Wrap it in key(request.requestId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                    PermissionOptions(options, enabled = online && !sent) { option ->
                    ^
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsWorkstreamScreenParentOf7a30bfd1AndAcceptsFixed() {
        check(
            kotlin(
                """
                package dev.parthd.android.workstreams

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.model.CloudState
                import dev.parthd.protocol.Workstream

                @Composable
                internal fun WorkstreamScreenBefore(state: CloudState<List<Workstream>>, id: String) {
                    var tab by rememberSaveable { mutableStateOf(id) }
                    var sheetOpen by rememberSaveable { mutableStateOf(false) }
                }

                @Composable
                internal fun WorkstreamScreenFixed(state: CloudState<List<Workstream>>, id: String) {
                    key(id) {
                        var tab by rememberSaveable { mutableStateOf(id) }
                        var sheetOpen by rememberSaveable { mutableStateOf(false) }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/workstreams/test.kt:14: Error: rememberSaveable holds state while id is in scope without key(id). Wrap it in key(id) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var tab by rememberSaveable { mutableStateOf(id) }
                           ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/workstreams/test.kt:15: Error: rememberSaveable holds state while id is in scope without key(id). Wrap it in key(id) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var sheetOpen by rememberSaveable { mutableStateOf(false) }
                                 ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsPartialCompositeKeyAndAcceptsFullCompositeOrTypedKey() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.text.input.rememberTextFieldState
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.key
                import dev.parthd.android.model.ChatController
                import dev.parthd.android.model.SessionKey

                @Composable
                fun ChatPartialKey(controller: ChatController) {
                    key(controller.sessionId) {
                        val draft = rememberTextFieldState()
                    }
                }

                @Composable
                fun ChatFullKey(controller: ChatController) {
                    key(controller.machineId, controller.sessionId) {
                        val draft = rememberTextFieldState()
                    }
                }

                @Composable
                fun ChatTypedKey(session: SessionKey) {
                    key(session) {
                        val draft = rememberTextFieldState()
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:12: Error: rememberTextFieldState holds state while controller.machineId, controller.sessionId is in scope without key(controller.machineId, controller.sessionId). Wrap it in key(controller.machineId, controller.sessionId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                    val draft = rememberTextFieldState()
                                ~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun ignoresNonEntityComposablesNonMutableRememberAndSuppressedState() {
        check(
            kotlin(
                """
                package dev.parthd.android.settings

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.model.ChatController
                import dev.parthd.android.model.FocusRequester

                @Composable
                fun AppearanceScreen(dark: Boolean) {
                    var listing by rememberSaveable { mutableStateOf(false) }
                }

                @Composable
                fun NonMutableRemember(controller: ChatController) {
                    val focus = remember { FocusRequester() }
                    val id = remember(controller) { controller.sessionId }
                }

                @Composable
                fun SuppressedState(machineId: String?) {
                    @Suppress("UnkeyedEntityState")
                    var kept by rememberSaveable { mutableStateOf<String?>(null) }
                }

                @Composable
                fun OptionalMetadataParam(orchestratorId: String, listed: dev.parthd.android.model.MissionRow?) {
                    androidx.compose.runtime.key(orchestratorId) {
                        var open by rememberSaveable { mutableStateOf(false) }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsPrivateHelperWhenAnyCallSiteOmitsKey() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.model.MachineUi

                @Composable
                fun MachineHost(ui: MachineUi) {
                    key(ui.machine.id) { Body(ui) }
                    Body(ui)
                }

                @Composable
                private fun Body(ui: MachineUi) {
                    var open by rememberSaveable { mutableStateOf(false) }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/test.kt:19: Error: rememberSaveable holds state while ui.machine.id is in scope without key(ui.machine.id). Wrap it in key(ui.machine.id) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var open by rememberSaveable { mutableStateOf(false) }
                            ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsUnkeyedRememberLazyListStateAndAcceptsKeyed() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.lazy.rememberLazyListState
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.key

                @Composable
                fun TranscriptUnkeyed(machineId: String, sessionId: String) {
                    val listState = rememberLazyListState()
                }

                @Composable
                fun TranscriptKeyed(machineId: String, sessionId: String) {
                    key(machineId, sessionId) {
                        val listState = rememberLazyListState()
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:9: Error: rememberLazyListState holds state while machineId, sessionId is in scope without key(machineId, sessionId). Wrap it in key(machineId, sessionId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                val listState = rememberLazyListState()
                                ~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsPrivateBodyWhenAllCallSitesAreKeyed() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.lazy.rememberLazyListState
                import androidx.compose.foundation.text.input.rememberTextFieldState
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.model.ChatController
                import dev.parthd.android.model.MachineUi

                @Composable
                fun ChatHost(controller: ChatController) {
                    key(controller.machineId, controller.sessionId) {
                        ChatBody(controller)
                    }
                }

                @Composable
                private fun ChatBody(controller: ChatController) {
                    val draft = rememberTextFieldState()
                    val listState = rememberLazyListState()
                }

                @Composable
                fun MachineHostKeyed(ui: MachineUi) {
                    key(ui.machine.id) { MachineBody(ui) }
                }

                @Composable
                private fun MachineBody(ui: MachineUi) {
                    var open by rememberSaveable { mutableStateOf(false) }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun checksChainedPrivateCallersForKeyedAndUnkeyedLinks() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.model.MachineUi

                @Composable
                fun KeyedChainHost(ui: MachineUi) {
                    key(ui.machine.id) { KeyedMiddle(ui) }
                }

                @Composable
                private fun KeyedMiddle(ui: MachineUi) {
                    KeyedLeaf(ui)
                    KeyedLeaf(ui)
                }

                @Composable
                private fun KeyedLeaf(ui: MachineUi) {
                    var open by rememberSaveable { mutableStateOf(false) }
                }

                @Composable
                fun PartialChainHost(ui: MachineUi) {
                    key(ui.machine.id) { PartialMiddle(ui) }
                    PartialMiddle(ui)
                }

                @Composable
                private fun PartialMiddle(ui: MachineUi) {
                    PartialLeaf(ui)
                }

                @Composable
                private fun PartialLeaf(ui: MachineUi) {
                    var open by rememberSaveable { mutableStateOf(false) }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/test.kt:40: Error: rememberSaveable holds state while ui.machine.id is in scope without key(ui.machine.id). Wrap it in key(ui.machine.id) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var open by rememberSaveable { mutableStateOf(false) }
                            ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsUnkeyedRememberScrollStateAndAcceptsKeyed() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.key

                @Composable
                fun PanelUnkeyed(machineId: String, sessionId: String) {
                    val scroll = rememberScrollState()
                }

                @Composable
                fun PanelKeyed(machineId: String, sessionId: String) {
                    key(machineId, sessionId) {
                        val scroll = rememberScrollState()
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:9: Error: rememberScrollState holds state while machineId, sessionId is in scope without key(machineId, sessionId). Wrap it in key(machineId, sessionId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                val scroll = rememberScrollState()
                             ~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsUnkeyedCrossFileInternalStatefulChildAndAcceptsKeyed() {
        check(
            kotlin(
                "src/dev/parthd/android/chat/OptionsList.kt",
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.setValue
                import dev.parthd.protocol.PermissionOption

                @Composable
                internal fun OptionsList(options: List<PermissionOption>) {
                    OptionsListInner(options)
                }

                @Composable
                private fun OptionsListInner(options: List<PermissionOption>) {
                    var highlight by remember(options) { mutableIntStateOf(0) }
                }
                """,
            ).indented(),
            kotlin(
                "src/dev/parthd/android/chat/PromptHost.kt",
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.key
                import dev.parthd.protocol.PermissionRequest

                @Composable
                internal fun PromptUnkeyed(request: PermissionRequest) {
                    OptionsList(request.options)
                }

                @Composable
                internal fun PromptKeyed(request: PermissionRequest) {
                    key(request.requestId) {
                        OptionsList(request.options)
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/PromptHost.kt:9: Error: OptionsList holds state (remember in OptionsListInner) while request.requestId is in scope without key(request.requestId). Wrap it in key(request.requestId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                OptionsList(request.options)
                ~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsSplitCompositeKeyAcrossPrivateCallerChainAndFlagsIncomplete() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.text.input.rememberTextFieldState
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.key
                import dev.parthd.android.model.ChatController

                @Composable
                fun HostSplit(controller: ChatController) {
                    key(controller.machineId) {
                        MiddleSplit(controller)
                    }
                }

                @Composable
                private fun MiddleSplit(controller: ChatController) {
                    key(controller.sessionId) {
                        LeafSplit(controller)
                    }
                }

                @Composable
                private fun LeafSplit(controller: ChatController) {
                    val draft = rememberTextFieldState()
                }

                @Composable
                fun HostSplitLeafOwnPart(controller: ChatController) {
                    key(controller.machineId) {
                        LeafOwnPart(controller)
                    }
                }

                @Composable
                private fun LeafOwnPart(controller: ChatController) {
                    key(controller.sessionId) {
                        val draft = rememberTextFieldState()
                    }
                }

                @Composable
                fun HostIncomplete(controller: ChatController) {
                    MiddleIncomplete(controller)
                }

                @Composable
                private fun MiddleIncomplete(controller: ChatController) {
                    key(controller.sessionId) {
                        LeafIncomplete(controller)
                    }
                }

                @Composable
                private fun LeafIncomplete(controller: ChatController) {
                    val draft = rememberTextFieldState()
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:55: Error: rememberTextFieldState holds state while controller.machineId, controller.sessionId is in scope without key(controller.machineId, controller.sessionId). Wrap it in key(controller.machineId, controller.sessionId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                val draft = rememberTextFieldState()
                            ~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsStateInEscapingLambdaAndKeyArgumentEvaluation() {
        check(
            uiStubs,
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.setValue
                import dev.parthd.android.ui.Column

                @Composable
                fun ReturnedLambda(requestId: String) {
                    val content: @Composable () -> Unit = key(requestId) {
                        {
                            var count by remember { mutableIntStateOf(0) }
                        }
                    }
                    content()
                }

                @Composable
                fun AssignedLambda(requestId: String) {
                    var slot: (@Composable () -> Unit)? = null
                    key(requestId) {
                        slot = {
                            var count by remember { mutableIntStateOf(0) }
                        }
                    }
                    slot?.invoke()
                }

                @Composable
                fun CallbackEscapedLambda(requestId: String, register: (@Composable () -> Unit) -> Unit) {
                    key(requestId) {
                        register {
                            var count by remember { mutableIntStateOf(0) }
                        }
                    }
                }

                @Composable
                fun StateInKeyArgument(requestId: String) {
                    key(requestId, remember { mutableStateOf(0) }) {
                    }
                }

                @Composable
                fun ExecutedInsideKeyBody(requestId: String, items: List<String>) {
                    key(requestId) {
                        Column {
                            items.forEach { _ ->
                                var count by remember { mutableIntStateOf(0) }
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:16: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                        var count by remember { mutableIntStateOf(0) }
                                     ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:27: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                        var count by remember { mutableIntStateOf(0) }
                                     ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:37: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                        var count by remember { mutableIntStateOf(0) }
                                     ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:44: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                key(requestId, remember { mutableStateOf(0) }) {
                               ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            4 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsDiamondWithTwoKeyedPathsThenUnkeyedPathThroughSameHelper() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.setValue

                @Composable
                private fun DiamondLeaf() {
                    var count by remember { mutableIntStateOf(0) }
                }

                @Composable
                private fun DiamondMid1() {
                    DiamondLeaf()
                }

                @Composable
                private fun DiamondMid2() {
                    DiamondLeaf()
                }

                @Composable
                private fun DiamondMid3() {
                    DiamondLeaf()
                }

                @Composable
                private fun DiamondHub(tag: String) {
                    key(tag) { DiamondMid1() }
                    key(tag) { DiamondMid2() }
                    DiamondMid3()
                }

                @Composable
                fun DiamondHostUnkeyed(requestId: String) {
                    DiamondHub(requestId)
                }

                @Composable
                fun DiamondHostKeyed(requestId: String) {
                    key(requestId) {
                        DiamondHub(requestId)
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:39: Error: DiamondHub holds state (remember in DiamondLeaf) while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                DiamondHub(requestId)
                ~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun terminatesOnRecursiveGraphAndFlagsUnkeyedCalls() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.setValue

                @Composable
                private fun SelfRec(depth: Int) {
                    var step by remember { mutableIntStateOf(0) }
                    if (depth > 0) SelfRec(depth - 1)
                }

                @Composable
                private fun RecLeaf() {
                    var count by remember { mutableIntStateOf(0) }
                }

                @Composable
                private fun MutualA(depth: Int) {
                    if (depth > 0) MutualB(depth - 1)
                }

                @Composable
                private fun MutualB(depth: Int) {
                    RecLeaf()
                    if (depth > 0) MutualA(depth - 1)
                }

                @Composable
                fun RecHostUnkeyed(requestId: String) {
                    SelfRec(2)
                    MutualA(2)
                }

                @Composable
                fun RecHostKeyed(requestId: String) {
                    key(requestId) {
                        SelfRec(2)
                        MutualA(2)
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:34: Error: SelfRec holds state (remember) while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                SelfRec(2)
                ~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:35: Error: MutualA holds state (remember in RecLeaf) while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                MutualA(2)
                ~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsProjectCaptureComposableAndCrossinlineEscapes() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.setValue

                private object CaptureHolder {
                    var slot: (@Composable () -> Unit)? = null
                }

                @Composable
                private fun CaptureField(content: @Composable () -> Unit) {
                    CaptureHolder.slot = content
                }

                @Composable
                private fun CaptureState(content: @Composable () -> Unit) {
                    val saved = remember { mutableStateOf(content) }
                    CaptureHolder.slot = saved.value
                }

                @Composable
                private fun CaptureForwarded(content: @Composable () -> Unit) {
                    CaptureField(content)
                }

                private inline fun CaptureCrossinline(crossinline content: @Composable () -> Unit) {
                    CaptureHolder.slot = { content() }
                }

                @Composable
                private inline fun CaptureComposableCrossinline(crossinline content: @Composable () -> Unit) {
                    CaptureHolder.slot = { content() }
                }

                @Composable
                fun HostCaptureField(requestId: String) {
                    key(requestId) {
                        CaptureField {
                            var count by remember { mutableIntStateOf(0) }
                        }
                    }
                    CaptureHolder.slot?.invoke()
                }

                @Composable
                fun HostCaptureState(requestId: String) {
                    key(requestId) {
                        CaptureState {
                            var count by remember { mutableIntStateOf(0) }
                        }
                    }
                    CaptureHolder.slot?.invoke()
                }

                @Composable
                fun HostCaptureForwarded(requestId: String) {
                    key(requestId) {
                        CaptureForwarded {
                            var count by remember { mutableIntStateOf(0) }
                        }
                    }
                    CaptureHolder.slot?.invoke()
                }

                @Composable
                fun HostCaptureCrossinline(requestId: String) {
                    key(requestId) {
                        CaptureCrossinline {
                            var count by remember { mutableIntStateOf(0) }
                        }
                    }
                    CaptureHolder.slot?.invoke()
                }

                @Composable
                fun HostCaptureComposableCrossinline(requestId: String) {
                    key(requestId) {
                        CaptureComposableCrossinline {
                            var count by remember { mutableIntStateOf(0) }
                        }
                    }
                    CaptureHolder.slot?.invoke()
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/CaptureHolder.kt:44: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                        var count by remember { mutableIntStateOf(0) }
                                     ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/CaptureHolder.kt:54: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                        var count by remember { mutableIntStateOf(0) }
                                     ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/CaptureHolder.kt:64: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                        var count by remember { mutableIntStateOf(0) }
                                     ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/CaptureHolder.kt:74: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                        var count by remember { mutableIntStateOf(0) }
                                     ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/CaptureHolder.kt:84: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                        var count by remember { mutableIntStateOf(0) }
                                     ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            5 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsComposeLayoutsLazyItemsBranchesAndInPlaceProjectWrappers() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.Box
                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.lazy.items
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.setValue

                @Composable
                private fun DirectWrapper(content: @Composable () -> Unit) {
                    content()
                }

                @Composable
                private fun LayoutWrapper(content: @Composable () -> Unit) {
                    Column {
                        content()
                    }
                }

                @Composable
                fun KeyedComposeControls(requestId: String, entries: List<String>, show: Boolean, mode: Int) {
                    key(requestId) {
                        Column {
                            var a by remember { mutableIntStateOf(0) }
                            Row {
                                var b by remember { mutableIntStateOf(0) }
                            }
                            Box {
                                var c by remember { mutableIntStateOf(0) }
                            }
                            if (show) {
                                var d by remember { mutableIntStateOf(0) }
                            } else {
                                when (mode) {
                                    0 -> {
                                        var e by remember { mutableIntStateOf(0) }
                                    }
                                    else -> {
                                        var f by remember { mutableIntStateOf(0) }
                                    }
                                }
                            }
                            LazyColumn {
                                item {
                                    var g by remember { mutableIntStateOf(0) }
                                }
                                items(entries) { _ ->
                                    var h by remember { mutableIntStateOf(0) }
                                }
                            }
                            DirectWrapper {
                                var i by remember { mutableIntStateOf(0) }
                            }
                            LayoutWrapper {
                                var j by remember { mutableIntStateOf(0) }
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsDefaultArgumentLambdaEscapes() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableIntStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.setValue

                private object DefaultCaptureHolder {
                    var slot: (@Composable () -> Unit)? = null
                }

                @Composable
                private fun DefaultStoreWrapper(
                    content: @Composable () -> Unit,
                    capture: Unit = run { DefaultCaptureHolder.slot = content },
                ) {
                    content()
                }

                @Composable
                private fun DefaultAliasWrapper(
                    content: @Composable () -> Unit,
                    alias: @Composable () -> Unit = content,
                ) {
                    content()
                }

                @Composable
                private fun DefaultLambdaWrapper(
                    content: @Composable () -> Unit,
                    deferred: () -> Unit = { DefaultCaptureHolder.slot = content },
                ) {
                    content()
                }

                @Composable
                fun HostDefaultStore(requestId: String) {
                    key(requestId) {
                        DefaultStoreWrapper(
                            content = {
                                var count by remember { mutableIntStateOf(0) }
                            },
                        )
                    }
                    DefaultCaptureHolder.slot?.invoke()
                }

                @Composable
                fun HostDefaultAlias(requestId: String) {
                    key(requestId) {
                        DefaultAliasWrapper(
                            content = {
                                var count by remember { mutableIntStateOf(0) }
                            },
                        )
                    }
                }

                @Composable
                fun HostDefaultLambda(requestId: String) {
                    key(requestId) {
                        DefaultLambdaWrapper(
                            content = {
                                var count by remember { mutableIntStateOf(0) }
                            },
                        )
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/DefaultCaptureHolder.kt:43: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                            var count by remember { mutableIntStateOf(0) }
                                         ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/DefaultCaptureHolder.kt:55: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                            var count by remember { mutableIntStateOf(0) }
                                         ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/DefaultCaptureHolder.kt:66: Error: remember holds mutable state while requestId is in scope without key(requestId). Wrap it in key(requestId) { ... } so switching entities resets this state and its children. [UnkeyedEntityState]
                            var count by remember { mutableIntStateOf(0) }
                                         ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsSaveableStateProviderAndTextFieldDecoratorsUnderKey() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.text.BasicSecureTextField
                import androidx.compose.foundation.text.BasicTextField
                import androidx.compose.foundation.text.input.TextFieldState
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.saveable.SaveableStateHolder

                @Composable
                fun KeyedComposeApis(requestId: String, holder: SaveableStateHolder, state: TextFieldState) {
                    key(requestId) {
                        holder.SaveableStateProvider("pane") {
                            remember { mutableStateOf(0) }
                        }
                    }
                    key(requestId) {
                        BasicTextField(
                            state = state,
                            decorator = { inner ->
                                remember { mutableStateOf(0) }
                                inner()
                            },
                        )
                    }
                    key(requestId) {
                        BasicSecureTextField(
                            state = state,
                            decorator = { inner ->
                                remember { mutableStateOf(0) }
                                inner()
                            },
                        )
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsUnkeyedStateWithMachineIdParameterAndAcceptsKeyed() {
        check(
            kotlin(
                """
                package dev.parthd.android

                @JvmInline
                value class MachineId(val value: String)
                """,
            ).indented(),
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.MachineId

                @Composable
                fun UnkeyedDirectMachineId(machineId: MachineId) {
                    var picked by rememberSaveable { mutableStateOf("") }
                }

                @Composable
                fun KeyedDirectMachineId(machineId: MachineId) {
                    key(machineId) {
                        var picked by rememberSaveable { mutableStateOf("") }
                    }
                }

                @Composable
                fun UnkeyedTypedMachineId(target: MachineId) {
                    var picked by rememberSaveable { mutableStateOf("") }
                }

                @Composable
                fun KeyedTypedMachineId(target: MachineId) {
                    key(target) {
                        var picked by rememberSaveable { mutableStateOf("") }
                    }
                }

                @Composable
                fun KeyedPrivateHelperCaller(machineId: MachineId) {
                    key(machineId) {
                        PrivateMachineIdBody(machineId)
                    }
                }

                @Composable
                private fun PrivateMachineIdBody(target: MachineId) {
                    var picked by rememberSaveable { mutableStateOf("") }
                }

                @Composable
                fun NullableTypedMachineId(target: MachineId?) {
                    var picked by rememberSaveable { mutableStateOf("") }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:13: Error: rememberSaveable holds state while machineId is in scope without key(machineId). Wrap it in key(machineId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var picked by rememberSaveable { mutableStateOf("") }
                              ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:25: Error: rememberSaveable holds state while target is in scope without key(target). Wrap it in key(target) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var picked by rememberSaveable { mutableStateOf("") }
                              ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsUnkeyedStateWithValueClassEntityDtoGettersAndAcceptsKeyed() {
        check(
            kotlin(
                """
                package dev.parthd.android

                @JvmInline
                value class MachineId(val value: String)

                data class Machine(val id: MachineId, val name: String)
                data class MachineUi(val machine: Machine)
                data class SessionSummary(val id: String, val machineId: MachineId)
                data class OpenSession(val machineId: MachineId, val sessionId: String)
                data class SessionKey(val machineId: MachineId, val sessionId: String)
                """,
            ).indented(),
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.MachineUi
                import dev.parthd.android.OpenSession
                import dev.parthd.android.SessionKey
                import dev.parthd.android.SessionSummary

                @Composable
                fun UnkeyedMachineUi(ui: MachineUi) {
                    var open by rememberSaveable { mutableStateOf(false) }
                }

                @Composable
                fun KeyedMachineUi(ui: MachineUi) {
                    key(ui.machine.id) {
                        var open by rememberSaveable { mutableStateOf(false) }
                    }
                }

                @Composable
                fun PartialOpenSession(open: OpenSession) {
                    key(open.sessionId) {
                        var draft by rememberSaveable { mutableStateOf("") }
                    }
                }

                @Composable
                fun KeyedOpenSession(open: OpenSession) {
                    key(open.machineId, open.sessionId) {
                        var draft by rememberSaveable { mutableStateOf("") }
                    }
                }

                @Composable
                fun KeyedSessionKey(session: SessionKey) {
                    key(session) {
                        var draft by rememberSaveable { mutableStateOf("") }
                    }
                }

                @Composable
                fun UnkeyedSessionSummary(summary: SessionSummary) {
                    var expanded by rememberSaveable { mutableStateOf(false) }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:16: Error: rememberSaveable holds state while ui.machine.id is in scope without key(ui.machine.id). Wrap it in key(ui.machine.id) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var open by rememberSaveable { mutableStateOf(false) }
                            ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:29: Error: rememberSaveable holds state while open.machineId, open.sessionId is in scope without key(open.machineId, open.sessionId). Wrap it in key(open.machineId, open.sessionId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                    var draft by rememberSaveable { mutableStateOf("") }
                                 ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:49: Error: rememberSaveable holds state while summary.machineId, summary.id is in scope without key(summary.machineId, summary.id). Wrap it in key(summary.machineId, summary.id) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var expanded by rememberSaveable { mutableStateOf(false) }
                                ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsUnkeyedStateWithMachineIdAndRequestIdParts() {
        check(
            kotlin(
                """
                package dev.parthd.android

                @JvmInline
                value class MachineId(val value: String)

                data class Pending(val machineId: MachineId, val requestId: String)
                """,
            ).indented(),
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.Pending

                @Composable
                fun UnkeyedPending(request: Pending) {
                    var picked by rememberSaveable { mutableStateOf("") }
                }

                @Composable
                fun PartialPending(request: Pending) {
                    key(request.requestId) {
                        var picked by rememberSaveable { mutableStateOf("") }
                    }
                }

                @Composable
                fun KeyedPending(request: Pending) {
                    key(request.machineId, request.requestId) {
                        var picked by rememberSaveable { mutableStateOf("") }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:13: Error: rememberSaveable holds state while request.machineId, request.requestId is in scope without key(request.machineId, request.requestId). Wrap it in key(request.machineId, request.requestId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                var picked by rememberSaveable { mutableStateOf("") }
                              ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:19: Error: rememberSaveable holds state while request.machineId, request.requestId is in scope without key(request.machineId, request.requestId). Wrap it in key(request.machineId, request.requestId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                    var picked by rememberSaveable { mutableStateOf("") }
                                  ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsIncompleteCompositeKeysForPendingRequestSessionSummaryAndFolderKey() {
        check(
            kotlin(
                """
                package dev.parthd.android

                @JvmInline
                value class MachineId(val value: String)

                sealed interface PendingRequest {
                    val machineId: MachineId
                    val sessionId: String
                    val requestId: String
                }

                data class SessionSummary(val id: String, val machineId: MachineId)
                data class FolderKey(val machineId: MachineId, val path: String)
                """,
            ).indented(),
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.saveable.rememberSaveable
                import androidx.compose.runtime.setValue
                import dev.parthd.android.FolderKey
                import dev.parthd.android.PendingRequest
                import dev.parthd.android.SessionSummary

                @Composable
                fun PartialPendingRequest(request: PendingRequest) {
                    key(request.machineId, request.sessionId) {
                        var picked by rememberSaveable { mutableStateOf("") }
                    }
                }

                @Composable
                fun KeyedPendingRequest(request: PendingRequest) {
                    key(request.machineId, request.requestId) {
                        var picked by rememberSaveable { mutableStateOf("") }
                    }
                }

                @Composable
                fun PartialSessionSummary(session: SessionSummary) {
                    key(session.machineId) {
                        var expanded by rememberSaveable { mutableStateOf(false) }
                    }
                }

                @Composable
                fun KeyedSessionSummary(session: SessionSummary) {
                    key(session.machineId, session.id) {
                        var expanded by rememberSaveable { mutableStateOf(false) }
                    }
                }

                @Composable
                fun PartialFolderKey(folder: FolderKey) {
                    key(folder.machineId) {
                        var open by rememberSaveable { mutableStateOf(false) }
                    }
                }

                @Composable
                fun KeyedFolderKey(folder: FolderKey) {
                    key(folder.machineId, folder.path) {
                        var open by rememberSaveable { mutableStateOf(false) }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:16: Error: rememberSaveable holds state while request.machineId, request.requestId is in scope without key(request.machineId, request.requestId). Wrap it in key(request.machineId, request.requestId) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                    var picked by rememberSaveable { mutableStateOf("") }
                                  ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:30: Error: rememberSaveable holds state while session.machineId, session.id is in scope without key(session.machineId, session.id). Wrap it in key(session.machineId, session.id) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                    var expanded by rememberSaveable { mutableStateOf(false) }
                                    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:44: Error: rememberSaveable holds state while folder.machineId, folder.path is in scope without key(folder.machineId, folder.path). Wrap it in key(folder.machineId, folder.path) { ... } so switching or restoring another entity starts fresh. [UnkeyedEntityState]
                    var open by rememberSaveable { mutableStateOf(false) }
                                ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }
}

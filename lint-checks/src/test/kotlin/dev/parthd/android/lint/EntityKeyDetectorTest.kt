package dev.parthd.android.lint

import com.android.tools.lint.checks.infrastructure.LintDetectorTest.kotlin
import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import org.junit.Test

class EntityKeyDetectorTest {

    private val composeStubs: TestFile = kotlin(
        """
        package androidx.compose.runtime

        annotation class Composable
        interface MutableState<T> { var value: T }
        interface MutableIntState { var intValue: Int }
        class SnapshotStateMap<K, V> : LinkedHashMap<K, V>()

        fun <T> mutableStateOf(value: T): MutableState<T> = error("stub")
        fun mutableIntStateOf(value: Int): MutableIntState = error("stub")
        fun <K, V> mutableStateMapOf(): SnapshotStateMap<K, V> = error("stub")
        operator fun <T> MutableState<T>.getValue(thisObj: Any?, property: Any?): T = value
        operator fun <T> MutableState<T>.setValue(thisObj: Any?, property: Any?, value: T) {}
        operator fun MutableIntState.getValue(thisObj: Any?, property: Any?): Int = intValue
        operator fun MutableIntState.setValue(thisObj: Any?, property: Any?, value: Int) {}

        @Composable
        inline fun <T> remember(calculation: () -> T): T = calculation()

        @Composable
        inline fun <T> remember(key1: Any?, calculation: () -> T): T = calculation()

        @Composable
        inline fun <T> key(vararg keys: Any?, block: @Composable () -> T): T = block()
        """,
    ).indented()

    private val saveableStubs: TestFile = kotlin(
        """
        package androidx.compose.runtime.saveable

        import androidx.compose.runtime.Composable

        interface Saver<Original, Saveable : Any>

        @Composable
        fun <T : Any> rememberSaveable(
            vararg inputs: Any?,
            saver: Saver<T, out Any>? = null,
            key: String? = null,
            init: () -> T,
        ): T = init()
        """,
    ).indented()

    private val textInputStubs: TestFile = kotlin(
        """
        package androidx.compose.foundation.text.input

        import androidx.compose.runtime.Composable

        class TextFieldState(initialText: String = "")

        @Composable
        fun rememberTextFieldState(initialText: String = ""): TextFieldState = TextFieldState(initialText)
        """,
    ).indented()

    private val foundationStubs: TestFile = kotlin(
        """
        package androidx.compose.foundation

        import androidx.compose.runtime.Composable

        class ScrollState

        @Composable
        fun rememberScrollState(initial: Int = 0): ScrollState = ScrollState()
        """,
    ).indented()

    private val lazyStubs: TestFile = kotlin(
        """
        package androidx.compose.foundation.lazy

        import androidx.compose.runtime.Composable

        class LazyListState

        @Composable
        fun rememberLazyListState(
            initialFirstVisibleItemIndex: Int = 0,
            initialFirstVisibleItemScrollOffset: Int = 0,
        ): LazyListState = LazyListState()
        """,
    ).indented()

    private val domainStubs: TestFile = kotlin(
        """
        package dev.parthd.protocol

        data class AskUserQuestion(val index: Int, val question: String)
        data class AskUserRequest(val requestId: String, val questions: List<AskUserQuestion>)
        data class AskUserAnswer(val answers: List<String>)
        data class PermissionOption(val value: String, val label: String)
        data class PermissionRequest(val requestId: String, val options: List<PermissionOption>)
        data class PermissionAnswer(val option: String)
        data class Machine(val id: String, val name: String)
        data class Workstream(val id: String, val title: String)
        """,
    ).indented()

    private val appStubs: TestFile = kotlin(
        """
        package dev.parthd.android.model

        import dev.parthd.protocol.Machine

        data class MachineUi(val machine: Machine)
        data class SessionKey(val machineId: String, val sessionId: String)
        data class MissionRow(val machineId: String, val sessionId: String)
        class ChatController(val machineId: String, val sessionId: String)
        sealed interface CloudState<out T> {
            data class Loaded<T>(val value: T) : CloudState<T>
        }
        enum class DefaultField { Model, Reasoning, Autonomy }
        class FocusRequester
        """,
    ).indented()

    private fun check(vararg files: TestFile) = lint()
        .allowMissingSdk()
        .issues(EntityKeyDetector.ISSUE)
        .files(composeStubs, saveableStubs, foundationStubs, textInputStubs, lazyStubs, domainStubs, appStubs, *files)
        .run()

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
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.key
                import androidx.compose.runtime.mutableStateOf
                import androidx.compose.runtime.remember
                import androidx.compose.runtime.setValue
                import dev.parthd.protocol.PermissionAnswer
                import dev.parthd.protocol.PermissionRequest

                @Composable
                internal fun PermissionPromptBefore(request: PermissionRequest, onAnswer: (PermissionAnswer) -> Unit) {
                    var sent by remember(request.requestId) { mutableStateOf(false) }
                }

                @Composable
                internal fun PermissionPromptFixed(request: PermissionRequest, onAnswer: (PermissionAnswer) -> Unit) {
                    key(request.requestId) {
                        var sent by remember { mutableStateOf(false) }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:14: Error: remember(request.requestId) resets only this variable and leaves sibling or child composable state behind on entity switch. Wrap the entity body in key(request.requestId) { ... } instead. [UnkeyedEntityState]
                var sent by remember(request.requestId) { mutableStateOf(false) }
                            ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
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
}

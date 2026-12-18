package dev.parthd.android.lint

import com.android.tools.lint.checks.infrastructure.LintDetectorTest.kotlin
import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.checks.infrastructure.TestFiles.bytes
import com.android.tools.lint.checks.infrastructure.TestFiles.jar
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import java.io.File
import java.util.jar.JarFile
import org.junit.Test

class ComposeLayoutDetectorTest {

    private fun check(vararg files: TestFile) = lint()
        .allowMissingSdk()
        .issues(
            ComposeLayoutDetector.INTRINSIC_SUBCOMPOSE_ISSUE,
            ComposeLayoutDetector.NESTED_VERTICAL_SCROLL_ISSUE,
        )
        .files(precompiledStubsJar, *files)
        .run()

    @Test
    fun rejectsDirectIntrinsicSizeWrappingBoxWithConstraints() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier

                @Composable
                fun BrokenQuote() {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        BoxWithConstraints { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:13: Error: IntrinsicSize.Min wraps BoxWithConstraints, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    BoxWithConstraints { }
                    ~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsTransitiveIntrinsicSizeWrappingQuotedTablePastBug6b7e1b39() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat.markdown

                import androidx.compose.foundation.layout.Box
                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.fillMaxHeight
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.layout.padding
                import androidx.compose.foundation.layout.width
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp

                @Composable
                fun MarkdownBlocks(modifier: Modifier = Modifier) {
                    Column(modifier) { Block() }
                }

                @Composable
                private fun Block() {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        Box(Modifier.width(4.dp).fillMaxHeight()) {}
                        MarkdownBlocks(Modifier.padding(horizontal = 16.dp))
                    }
                    Table()
                }

                @Composable
                private fun Table() {
                    BoxWithConstraints { }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/markdown/test.kt:23: Error: IntrinsicSize.Min wraps MarkdownBlocks, which reaches BoxWithConstraints (via MarkdownBlocks -> Block -> Table) and throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                Row(Modifier.height(IntrinsicSize.Min)) {
                ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsIntrinsicSizeMaxWrappingSubcomposeLayoutViaLocalModifier() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.width
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.layout.SubcomposeLayout

                @Composable
                fun BrokenTabs() {
                    val tabModifier = Modifier.width(IntrinsicSize.Max)
                    Column(tabModifier) {
                        SubcomposeLayout { _ -> }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:14: Error: IntrinsicSize.Max wraps SubcomposeLayout, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Max and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    SubcomposeLayout { _ -> }
                    ~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsIntrinsicSizeWithoutSubcomposeLayout() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.Box
                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.fillMaxWidth
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.layout.width
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp

                @Composable
                fun CleanTabs() {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                        Column(Modifier.width(IntrinsicSize.Max)) {
                            Box(Modifier.fillMaxWidth().height(2.dp)) {}
                        }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun rejectsUnboundedVerticalScrollInsideScrollableBottomSheetPastBugB446576d() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.padding
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun BrokenNewMissionSheet(visible: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:15: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) { }
                           ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsUnboundedLazyColumnInsideScrollableBottomSheet() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.runtime.Composable
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun BrokenSheetList(visible: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss) {
                        LazyColumn { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:10: Error: Unbounded LazyColumn inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Replace LazyColumn with a Column, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    LazyColumn { }
                    ~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsTransitiveUnboundedScrollInsideScrollableBottomSheet() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.ColumnScope
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun BrokenModelSheet(visible: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss) {
                        ModelList()
                    }
                }

                @Composable
                private fun ColumnScope.ModelList() {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) { }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:13: Error: Scrollable BottomSheet calls ModelList, which reaches unbounded verticalScroll (via ModelList) and throws IllegalStateException at measurement time. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                BottomSheet(visible, onDismiss = onDismiss) {
                ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsNestedLazyColumnInsideVerticalScroll() {
        check(
            kotlin(
                """
                package dev.parthd.android.home

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier

                @Composable
                fun BrokenNestedScroll() {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LazyColumn { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/home/test.kt:13: Error: Unbounded LazyColumn inside an outer verticalScroll throws IllegalStateException at measurement time because the outer scroll passes infinite height constraints. Remove the nested scroll, cap the inner scrollable with Modifier.heightIn(max = ...), or combine them into one LazyColumn. [NestedVerticalScroll]
                    LazyColumn { }
                    ~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsMinOnlyHeightInInsideScrollableBottomSheet() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.heightIn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun MinOnlyDoesNotBoundMax(visible: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss) {
                        Column(Modifier.heightIn(min = 100.dp).verticalScroll(rememberScrollState())) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:15: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    Column(Modifier.heightIn(min = 100.dp).verticalScroll(rememberScrollState())) { }
                           ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsNonScrollableConditionalAndHeightBoundedSheets() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.Box
                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.layout.heightIn
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun CleanSheets(visible: Boolean, isModel: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss, scrollable = false) {
                        Column(Modifier.verticalScroll(rememberScrollState())) { }
                    }
                    BottomSheet(visible, onDismiss = onDismiss, scroll = null) {
                        LazyColumn { }
                    }
                    BottomSheet(visible, onDismiss = onDismiss, scrollable = !isModel) {
                        if (isModel) Column(Modifier.verticalScroll(rememberScrollState())) { }
                    }
                    BottomSheet(
                        visible,
                        onDismiss = onDismiss,
                        scroll = if (!isModel) ({ rememberScrollState() }) else null,
                    ) {
                        if (isModel) LazyColumn { }
                    }
                    BottomSheet(visible, onDismiss = onDismiss) {
                        LazyColumn(Modifier.heightIn(max = 280.dp)) { }
                        Box(Modifier.height(200.dp)) {
                            Column(Modifier.verticalScroll(rememberScrollState())) { }
                        }
                    }
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) { }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun rejectsIntrinsicSizeAppliedDirectlyToBoxWithConstraintsAndSubcomposeLayout() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.layout.size
                import androidx.compose.foundation.layout.width
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.layout.SubcomposeLayout
                import androidx.compose.ui.unit.dp

                @Composable
                fun DirectIntrinsic() {
                    BoxWithConstraints(Modifier.height(IntrinsicSize.Min)) { }
                    SubcomposeLayout(Modifier.width(IntrinsicSize.Max)) { _ -> }
                    BoxWithConstraints(Modifier.size(80.dp).height(IntrinsicSize.Min)) { }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:15: Error: IntrinsicSize.Min wraps BoxWithConstraints, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                BoxWithConstraints(Modifier.height(IntrinsicSize.Min)) { }
                ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:16: Error: IntrinsicSize.Max wraps SubcomposeLayout, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Max and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                SubcomposeLayout(Modifier.width(IntrinsicSize.Max)) { _ -> }
                ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:17: Error: IntrinsicSize.Min wraps BoxWithConstraints, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                BoxWithConstraints(Modifier.size(80.dp).height(IntrinsicSize.Min)) { }
                ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsFixedSizeChildOnQueriedAxisAndRejectsHeightInOrWrongAxis() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.layout.heightIn
                import androidx.compose.foundation.layout.size
                import androidx.compose.foundation.layout.width
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp

                @Composable
                fun FixedSizeIntrinsics() {
                    Column(Modifier.height(IntrinsicSize.Min)) {
                        BoxWithConstraints(Modifier.size(80.dp)) { }
                        BoxWithConstraints(Modifier.height(80.dp)) { }
                    }
                    Row(Modifier.width(IntrinsicSize.Max)) {
                        BoxWithConstraints(Modifier.width(80.dp)) { }
                    }
                    BoxWithConstraints(Modifier.height(IntrinsicSize.Min).size(80.dp)) { }
                    Column(Modifier.height(IntrinsicSize.Min)) {
                        BoxWithConstraints(Modifier.heightIn(max = 80.dp)) { }
                        BoxWithConstraints(Modifier.width(80.dp)) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:26: Error: IntrinsicSize.Min wraps BoxWithConstraints, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    BoxWithConstraints(Modifier.heightIn(max = 80.dp)) { }
                    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsLateHeightCapAfterVerticalScrollAndAcceptsEarlierCap() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.heightIn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun ModifierOrderInSheet(visible: Boolean, onDismiss: () -> Unit) {
                    val scrollFirst = Modifier.verticalScroll(rememberScrollState()).heightIn(max = 300.dp)
                    val capFirst = Modifier.heightIn(max = 300.dp).then(Modifier.verticalScroll(rememberScrollState()))
                    BottomSheet(visible, onDismiss = onDismiss) {
                        Column(Modifier.verticalScroll(rememberScrollState()).heightIn(max = 300.dp)) { }
                        Column(scrollFirst) { }
                        Column(capFirst) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:17: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    Column(Modifier.verticalScroll(rememberScrollState()).heightIn(max = 300.dp)) { }
                           ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/missions/test.kt:18: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    Column(scrollFirst) { }
                    ~~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsSavedVerticalScrollModifierDeclaredOutsideBottomSheet() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun SavedScrollModifier(visible: Boolean, onDismiss: () -> Unit) {
                    val inner = Modifier.verticalScroll(rememberScrollState())
                    BottomSheet(visible, onDismiss = onDismiss) {
                        Column(inner) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:14: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    Column(inner) { }
                    ~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsUnboundedLazyVerticalGridInsideVerticalScrollAndAcceptsBounded() {
        check(
            kotlin(
                """
                package dev.parthd.android.home

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.heightIn
                import androidx.compose.foundation.lazy.grid.GridCells
                import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp

                @Composable
                fun GridInsideScroll() {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LazyVerticalGrid(columns = GridCells.Fixed(2)) { }
                        LazyVerticalGrid(columns = GridCells.Fixed(2), modifier = Modifier.heightIn(max = 280.dp)) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/home/test.kt:16: Error: Unbounded LazyVerticalGrid inside an outer verticalScroll throws IllegalStateException at measurement time because the outer scroll passes infinite height constraints. Remove the nested scroll, cap the inner scrollable with Modifier.heightIn(max = ...), or combine them into one LazyColumn. [NestedVerticalScroll]
                    LazyVerticalGrid(columns = GridCells.Fixed(2)) { }
                    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsLazyColumnNestedInsideLazyColumn() {
        check(
            kotlin(
                """
                package dev.parthd.android.home

                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.runtime.Composable

                @Composable
                fun NestedLazyLists() {
                    LazyColumn {
                        item {
                            LazyColumn { }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/home/test.kt:10: Error: Unbounded LazyColumn inside an outer LazyColumn throws IllegalStateException at measurement time because the outer scroll passes infinite height constraints. Remove the nested scroll, cap the inner scrollable with Modifier.heightIn(max = ...), or combine them into one LazyColumn. [NestedVerticalScroll]
                        LazyColumn { }
                        ~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsScrollLambdaBottomSheetContainingVerticalScroll() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun ScrollLambdaSheet(visible: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss, scroll = { rememberScrollState() }) {
                        Column(Modifier.verticalScroll(rememberScrollState())) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:13: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    Column(Modifier.verticalScroll(rememberScrollState())) { }
                           ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun isolatesDialogOverlayFromOuterConstraintsWhileCheckingViolationsInsideDialog() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.window.Dialog
                import androidx.compose.ui.window.Popup
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun OverlayBoundary(visible: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss) {
                        Dialog {
                            Column(Modifier.verticalScroll(rememberScrollState())) { }
                        }
                    }
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        Popup {
                            BoxWithConstraints { }
                        }
                    }
                    Dialog {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            LazyColumn { }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:31: Error: Unbounded LazyColumn inside an outer verticalScroll throws IllegalStateException at measurement time because the outer scroll passes infinite height constraints. Remove the nested scroll, cap the inner scrollable with Modifier.heightIn(max = ...), or combine them into one LazyColumn. [NestedVerticalScroll]
                        LazyColumn { }
                        ~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsSuppressedNestedScrollAndIntrinsicSites() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import dev.parthd.android.ui.components.BottomSheet

                @Suppress("NestedVerticalScroll")
                @Composable
                fun SuppressedHost(visible: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss) {
                        Column(Modifier.verticalScroll(rememberScrollState())) { }
                    }
                }

                @Composable
                fun SuppressedInner(visible: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss) {
                        @Suppress("NestedVerticalScroll")
                        LazyColumn { }
                    }
                }

                @Suppress("IntrinsicSubcomposeLayout")
                @Composable
                fun SuppressedIntrinsic() {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        BoxWithConstraints { }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun rejectsScrollBoundedByExplicitAndAliasedDpUnspecifiedMax() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.heightIn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.Dp
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun UnspecifiedMax(visible: Boolean, onDismiss: () -> Unit) {
                    val limit = Dp.Unspecified
                    BottomSheet(visible, onDismiss = onDismiss) {
                        Column(Modifier.heightIn(max = Dp.Unspecified).verticalScroll(rememberScrollState())) { }
                        Column(Modifier.heightIn(max = limit).verticalScroll(rememberScrollState())) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:16: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    Column(Modifier.heightIn(max = Dp.Unspecified).verticalScroll(rememberScrollState())) { }
                           ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/missions/test.kt:17: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    Column(Modifier.heightIn(max = limit).verticalScroll(rememberScrollState())) { }
                           ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsCrossFileTransitiveIntrinsicChain() {
        check(
            kotlin(
                "src/dev/parthd/android/chat/Screen.kt",
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier

                @Composable
                fun Screen() {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        SharedBody()
                    }
                }
                """,
            ).indented(),
            kotlin(
                "src/dev/parthd/android/chat/SharedBody.kt",
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.runtime.Composable

                @Composable
                fun SharedBody() {
                    BoxWithConstraints { }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/Screen.kt:11: Error: IntrinsicSize.Min wraps SharedBody, which reaches BoxWithConstraints (via SharedBody) and throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                Row(Modifier.height(IntrinsicSize.Min)) {
                ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test(timeout = 10_000)
    fun rejectsIntrinsicChainWithComposableCycle() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier

                @Composable
                fun Screen() {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        NodeA()
                    }
                }

                @Composable
                private fun NodeA() {
                    NodeB()
                }

                @Composable
                private fun NodeB() {
                    NodeA()
                    Leaf()
                }

                @Composable
                private fun Leaf() {
                    BoxWithConstraints { }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:12: Error: IntrinsicSize.Min wraps NodeA, which reaches BoxWithConstraints (via NodeA -> NodeB -> Leaf) and throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                Row(Modifier.height(IntrinsicSize.Min)) {
                ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun boundsScrollSummaryAcrossBottomSheetWhilePreservingIntrinsicSummary() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun Outer(visible: Boolean, onDismiss: () -> Unit) {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        SheetHost(visible, onDismiss)
                    }
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SheetHost(visible, onDismiss)
                    }
                }

                @Composable
                private fun SheetHost(visible: Boolean, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss, scrollable = false) {
                        BoxWithConstraints { }
                        LazyColumn { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:17: Error: IntrinsicSize.Min wraps SheetHost, which reaches BoxWithConstraints (via SheetHost) and throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                Row(Modifier.height(IntrinsicSize.Min)) {
                ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsIntrinsicSizeWrappingForwardedContentLambda() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.RowScope
                import androidx.compose.foundation.layout.height
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier

                @Composable
                fun ForwardedLambda() {
                    val body: @Composable RowScope.() -> Unit = { BoxWithConstraints { } }
                    Row(Modifier.height(IntrinsicSize.Min), content = body)
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:13: Error: IntrinsicSize.Min wraps BoxWithConstraints, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                val body: @Composable RowScope.() -> Unit = { BoxWithConstraints { } }
                                                              ~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsIntrinsicSizeInsideIfAndWhenModifierBranches() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier

                @Composable
                fun ConditionalIntrinsics(flag: Boolean, mode: Int) {
                    Row(Modifier.then(if (flag) Modifier.height(IntrinsicSize.Min) else Modifier)) {
                        BoxWithConstraints { }
                    }
                    Row(
                        when (mode) {
                            0 -> Modifier.height(IntrinsicSize.Min)
                            else -> Modifier
                        },
                    ) {
                        BoxWithConstraints { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:13: Error: IntrinsicSize.Min wraps BoxWithConstraints, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    BoxWithConstraints { }
                    ~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:21: Error: IntrinsicSize.Min wraps BoxWithConstraints, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    BoxWithConstraints { }
                    ~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsNestedLazyColumnInsideHeightCappedVerticalScrollHost() {
        check(
            kotlin(
                """
                package dev.parthd.android.home

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.heightIn
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp

                @Composable
                fun CappedScrollHostWithLazyChild() {
                    Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                        LazyColumn { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/home/test.kt:15: Error: Unbounded LazyColumn inside an outer verticalScroll throws IllegalStateException at measurement time because the outer scroll passes infinite height constraints. Remove the nested scroll, cap the inner scrollable with Modifier.heightIn(max = ...), or combine them into one LazyColumn. [NestedVerticalScroll]
                    LazyColumn { }
                    ~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsLocalComposableLambdaInvokedOnlyInsidePopupUnderIntrinsicSize() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.window.Popup

                @Composable
                fun PopupLambdaInIntrinsic() {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        val content = @Composable { BoxWithConstraints { } }
                        Popup { content() }
                    }
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        val forwarded: @Composable () -> Unit = { BoxWithConstraints { } }
                        Popup(content = forwarded)
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun rejectsLocalComposableLambdaInvokedDirectlyUnderIntrinsicSize() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.BoxWithConstraints
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier

                @Composable
                fun DirectLambdaInIntrinsic() {
                    val outer = @Composable { BoxWithConstraints { } }
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        outer()
                    }
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        val inner = @Composable { BoxWithConstraints { } }
                        inner()
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:12: Error: IntrinsicSize.Min wraps BoxWithConstraints, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                val outer = @Composable { BoxWithConstraints { } }
                                          ~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:17: Error: IntrinsicSize.Min wraps BoxWithConstraints, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    val inner = @Composable { BoxWithConstraints { } }
                                              ~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsUnboundedConditionalVerticalScrollBranchInsideScrollingContainer() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.heightIn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun ConditionalScrollBranches(visible: Boolean, enabled: Boolean, mode: Int, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss) {
                        Column(Modifier.then(if (enabled) Modifier.verticalScroll(rememberScrollState()) else Modifier)) { }
                        Column(
                            when (mode) {
                                0 -> Modifier.verticalScroll(rememberScrollState())
                                1 -> Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())
                                else -> Modifier
                            },
                        ) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/test.kt:15: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                    Column(Modifier.then(if (enabled) Modifier.verticalScroll(rememberScrollState()) else Modifier)) { }
                                                      ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/missions/test.kt:18: Error: Unbounded verticalScroll inside a scrollable BottomSheet throws IllegalStateException at measurement time because BottomSheet already scrolls with infinite height constraints. Remove the inner verticalScroll, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet. [NestedVerticalScroll]
                            0 -> Modifier.verticalScroll(rememberScrollState())
                                 ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsBoundedConditionalVerticalScrollBranchInsideScrollingContainer() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.layout.heightIn
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun BoundedConditionalScrollBranches(visible: Boolean, enabled: Boolean, mode: Int, onDismiss: () -> Unit) {
                    BottomSheet(visible, onDismiss = onDismiss) {
                        Column(Modifier.then(if (enabled) Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState()) else Modifier)) { }
                        Column(Modifier.height(200.dp).then(if (enabled) Modifier.verticalScroll(rememberScrollState()) else Modifier)) { }
                        Column(
                            when (mode) {
                                0 -> Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())
                                else -> Modifier
                            },
                        ) { }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun rejectsDirectVerticalScrollModifierOnLazyListsEvenWithHeightBound() {
        check(
            kotlin(
                """
                package dev.parthd.android.home

                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.lazy.grid.GridCells
                import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
                import androidx.compose.foundation.rememberScrollState
                import androidx.compose.foundation.verticalScroll
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp
                import dev.parthd.android.ui.components.BottomSheet

                @Composable
                fun LazyWithDirectVerticalScroll(visible: Boolean, onDismiss: () -> Unit) {
                    LazyColumn(Modifier.height(200.dp).verticalScroll(rememberScrollState())) { }
                    LazyVerticalGrid(GridCells.Fixed(2), Modifier.height(200.dp).verticalScroll(rememberScrollState())) { }
                    BottomSheet(visible, onDismiss = onDismiss) {
                        LazyColumn(Modifier.height(200.dp).verticalScroll(rememberScrollState())) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/home/test.kt:16: Error: Applying Modifier.verticalScroll directly to LazyColumn throws IllegalStateException at measurement time because verticalScroll passes infinite height constraints to LazyColumn, which already scrolls vertically. Remove Modifier.verticalScroll from LazyColumn. [NestedVerticalScroll]
                LazyColumn(Modifier.height(200.dp).verticalScroll(rememberScrollState())) { }
                ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/home/test.kt:17: Error: Applying Modifier.verticalScroll directly to LazyVerticalGrid throws IllegalStateException at measurement time because verticalScroll passes infinite height constraints to LazyVerticalGrid, which already scrolls vertically. Remove Modifier.verticalScroll from LazyVerticalGrid. [NestedVerticalScroll]
                LazyVerticalGrid(GridCells.Fixed(2), Modifier.height(200.dp).verticalScroll(rememberScrollState())) { }
                ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/home/test.kt:19: Error: Applying Modifier.verticalScroll directly to LazyColumn throws IllegalStateException at measurement time because verticalScroll passes infinite height constraints to LazyColumn, which already scrolls vertically. Remove Modifier.verticalScroll from LazyColumn. [NestedVerticalScroll]
                    LazyColumn(Modifier.height(200.dp).verticalScroll(rememberScrollState())) { }
                    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsIntrinsicSizeWrappingLazyLayouts() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.layout.width
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.lazy.LazyRow
                import androidx.compose.foundation.lazy.grid.GridCells
                import androidx.compose.foundation.lazy.grid.LazyHorizontalGrid
                import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier

                @Composable
                fun IntrinsicWrappingLazyLayouts() {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        LazyColumn { }
                    }
                    Column(Modifier.width(IntrinsicSize.Max)) {
                        LazyRow { }
                    }
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        LazyVerticalGrid(GridCells.Fixed(2)) { }
                    }
                    Column(Modifier.width(IntrinsicSize.Max)) {
                        LazyHorizontalGrid(GridCells.Fixed(2)) { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/test.kt:19: Error: IntrinsicSize.Min wraps LazyColumn, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    LazyColumn { }
                    ~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:22: Error: IntrinsicSize.Max wraps LazyRow, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Max and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    LazyRow { }
                    ~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:25: Error: IntrinsicSize.Min wraps LazyVerticalGrid, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Min and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    LazyVerticalGrid(GridCells.Fixed(2)) { }
                    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/chat/test.kt:28: Error: IntrinsicSize.Max wraps LazyHorizontalGrid, which throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. Remove IntrinsicSize.Max and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead. [IntrinsicSubcomposeLayout]
                    LazyHorizontalGrid(GridCells.Fixed(2)) { }
                    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            4 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun acceptsIntrinsicSizeWrappingLazyLayoutsWithFixedQueriedAxis() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import androidx.compose.foundation.layout.Column
                import androidx.compose.foundation.layout.IntrinsicSize
                import androidx.compose.foundation.layout.Row
                import androidx.compose.foundation.layout.height
                import androidx.compose.foundation.layout.width
                import androidx.compose.foundation.lazy.LazyColumn
                import androidx.compose.foundation.lazy.LazyRow
                import androidx.compose.foundation.lazy.grid.GridCells
                import androidx.compose.foundation.lazy.grid.LazyHorizontalGrid
                import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.unit.dp

                @Composable
                fun FixedAxisLazyUnderIntrinsic() {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        LazyColumn(Modifier.height(200.dp)) { }
                    }
                    Column(Modifier.width(IntrinsicSize.Max)) {
                        LazyRow(Modifier.width(200.dp)) { }
                    }
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        LazyVerticalGrid(GridCells.Fixed(2), Modifier.height(200.dp)) { }
                    }
                    Column(Modifier.width(IntrinsicSize.Max)) {
                        LazyHorizontalGrid(GridCells.Fixed(2), Modifier.width(200.dp)) { }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    companion object {
        private val precompiledStubsJar: TestFile by lazy {
            val jarPath = requireNotNull(System.getProperty("lint.test.stubs.jar")) {
                "lint.test.stubs.jar system property not set; run via Gradle :lint-checks:test"
            }
            val jarFile = File(jarPath)
            require(jarFile.isFile) { "lint.test.stubs.jar not found at $jarPath" }
            val entries = ArrayList<TestFile>()
            JarFile(jarFile).use { jf ->
                val e = jf.entries()
                while (e.hasMoreElements()) {
                    val entry = e.nextElement()
                    if (!entry.isDirectory && (entry.name.endsWith(".class") || entry.name.endsWith(".kotlin_module"))) {
                        val content = jf.getInputStream(entry).use { it.readBytes() }
                        entries += bytes(entry.name, content)
                    }
                }
            }
            jar("libs/lint-test-stubs.jar", *entries.toTypedArray())
        }
    }
}

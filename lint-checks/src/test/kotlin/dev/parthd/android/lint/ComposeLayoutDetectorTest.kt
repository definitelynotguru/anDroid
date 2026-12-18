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

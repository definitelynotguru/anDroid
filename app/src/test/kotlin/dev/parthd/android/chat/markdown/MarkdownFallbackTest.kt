package dev.parthd.android.chat.markdown

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import ru.noties.jlatexmath.JLatexMathAndroid

@RunWith(RobolectricTestRunner::class)
class MarkdownFallbackTest {
    @get:Rule val compose = createComposeRule()

    @Before
    fun initMath() {
        // The library's init provider does not run under Robolectric.
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
    }

    @Test
    fun invalidTexShowsItsSource() {
        compose.setContent { FactoryTheme { MathBlock("\\notacommand{", FactoryTheme.type.body) } }
        compose.onAllNodesWithText("\\notacommand{").assertCountEquals(1)
    }

    @Test
    fun aStreamingDiagramShowsItsSourceWithoutTheViewer() {
        compose.setContent { FactoryTheme { MermaidBlock("graph TD; A-->B", closed = false) } }
        compose.onAllNodesWithText("graph TD; A-->B", substring = true).assertCountEquals(1)
        val opensViewer = SemanticsMatcher("opens the diagram viewer") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Mermaid diagram viewer" }
        compose.onAllNodes(opensViewer).assertCountEquals(0)
    }
}

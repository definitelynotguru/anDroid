package dev.parthd.android.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.markdown.Markdown
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val sample = """
## Plan

The fix touches **two files** and keeps the *public API* unchanged. See [the docs](https://factory.ai) or `README.md`.

1. Parse the diff
2. Render hunks
   - additions in green
   - deletions in red

- [x] parser
- [ ] renderer

> Quoted note from the spec.

| File | Added | Removed |
|:-----|------:|--------:|
| `Diff.kt` | 120 | 4 |
| `Changes.kt` | 88 | 0 |

```kotlin
fun main() {
    val greeting = "hi" // say hi
    println(greeting + 42)
}
```

Inline math ${'$'}e^{i\pi} + 1 = 0${'$'} sits in the text.

$$
\int_0^1 x^2\,dx = \frac{1}{3}
$$

---

Done.
""".trimIndent()

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h2400dp-xxhdpi")
class MarkdownScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun markdownDark() = compose.screenshot("markdown-dark") {
        Markdown(sample, FactoryTheme.type.body.copy(color = FactoryTheme.colors.textPrimary), Modifier.padding(16.dp))
    }

    @Test
    fun markdownLight() = compose.screenshot("markdown-light", dark = false) {
        Markdown(sample, FactoryTheme.type.body.copy(color = FactoryTheme.colors.textPrimary), Modifier.padding(16.dp))
    }
}

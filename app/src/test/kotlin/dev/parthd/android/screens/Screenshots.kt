package dev.parthd.android.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.Appearance
import dev.parthd.android.ui.theme.FactoryTheme
import java.io.File
import ru.noties.jlatexmath.JLatexMathAndroid
import androidx.test.core.app.ApplicationProvider

/**
 * Renders [content] at [width], a phone's by default, and writes it to `[dir]/[name].png` for review.
 * [prepare] runs after the first composition, for taps that put the content in the state to capture.
 */
fun ComposeContentTestRule.screenshot(
    name: String,
    dark: Boolean = true,
    appearance: Appearance = Appearance(),
    dir: File = File("build/screenshots"),
    width: Dp = 400.dp,
    prepare: ComposeContentTestRule.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    // The library's init provider does not run under Robolectric.
    JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
    setContent {
        FactoryTheme(dark = dark, appearance = appearance) {
            Box(Modifier.width(width).background(FactoryTheme.colors.page)) { content() }
        }
    }
    waitForIdle()
    prepare()
    waitForIdle()
    saveShot(name, dir)
}

/** Writes what the screen shows now to `[dir]/[name].png`, so a behavior test leaves its end state for review. */
fun SemanticsNodeInteractionsProvider.saveShot(name: String, dir: File = File("build/screenshots")) {
    val bitmap = onRoot().captureToImage().asAndroidBitmap()
    dir.mkdirs()
    File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
}

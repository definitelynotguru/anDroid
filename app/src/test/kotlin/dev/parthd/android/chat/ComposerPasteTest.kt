package dev.parthd.android.chat

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performSemanticsAction
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Pictures pasted into the composer, from a keyboard's clipboard strip or a long-press Paste. */
@RunWith(RobolectricTestRunner::class)
class ComposerPasteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val draft = TextFieldState()
    private val pasted = mutableListOf<Uri>()

    @Test
    fun aPastedPictureGoesToAttachmentsAndTypesNothing() {
        show()
        val shot = Uri.parse("content://media/external/images/media/42")
        clip(ClipData(ClipDescription("Screenshot", arrayOf("image/png")), ClipData.Item(shot)))

        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.PasteText)
        compose.waitForIdle()

        assertEquals(listOf(shot), pasted)
        assertEquals("", draft.text.toString())
    }

    @Test
    fun pastedTextStillTypes() {
        show()
        clip(ClipData.newPlainText("note", "run the tests"))

        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.PasteText)
        compose.waitForIdle()

        assertEquals(emptyList<Uri>(), pasted)
        assertEquals("run the tests", draft.text.toString())
    }

    @Test
    fun aPasteWithTextAndAPictureSplitsBetweenTheDraftAndAttachments() {
        show()
        val shot = Uri.parse("content://media/external/images/media/42")
        val data = ClipData(ClipDescription("Mixed", arrayOf("text/plain", "image/png")), ClipData.Item("run the tests"))
        data.addItem(ClipData.Item(shot))
        clip(data)

        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.PasteText)
        compose.waitForIdle()

        assertEquals(listOf(shot), pasted)
        assertEquals("run the tests", draft.text.toString())
    }

    @Test
    fun everyPastedPictureArrivesInOrder() {
        show()
        val first = Uri.parse("content://media/external/images/media/1")
        val second = Uri.parse("content://media/external/images/media/2")
        val data = ClipData(ClipDescription("Two", arrayOf("image/png")), ClipData.Item(first))
        data.addItem(ClipData.Item(second))
        clip(data)

        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.PasteText)
        compose.waitForIdle()

        assertEquals(listOf(first, second), pasted)
        assertEquals("", draft.text.toString())
    }

    @Test
    fun anImagePasteWithoutAUriAttachesNothingAndKeepsItsText() {
        show()
        clip(ClipData(ClipDescription("No uri", arrayOf("image/png")), ClipData.Item("alt text")))

        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.PasteText)
        compose.waitForIdle()

        assertEquals(emptyList<Uri>(), pasted)
        assertEquals("alt text", draft.text.toString())
    }

    private fun show() {
        compose.setContent {
            FactoryTheme {
                Composer(
                    draft = draft,
                    prompt = ComposerPrompt.Message,
                    status = StatusMode.Idle,
                    queued = 0,
                    working = false,
                    block = SendBlock.Empty,
                    onSend = {},
                    onStop = {},
                    controls = {},
                    rotatePhrases = false,
                    onPasteImages = { pasted += it },
                )
            }
        }
    }

    private fun clip(data: ClipData) {
        compose.activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(data)
    }
}

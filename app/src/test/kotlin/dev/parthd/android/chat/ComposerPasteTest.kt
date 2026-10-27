package dev.parthd.android.chat

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performSemanticsAction
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Pictures pasted into the composer, from a keyboard's clipboard strip or a long-press Paste. */
@RunWith(RobolectricTestRunner::class)
class ComposerPasteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val draft = TextFieldState()
    private val pasted = mutableListOf<PastedImages>()
    private val shot = Uri.parse("content://media/external/images/media/42")

    private fun pastedUris() = pasted.flatMap { paste -> paste.images.map { it.uri } }

    @Test
    fun aPastedPictureGoesToAttachmentsAndTypesNothing() {
        show()
        clip(ClipData(ClipDescription("Screenshot", arrayOf("image/png")), ClipData.Item(shot)))

        paste()

        assertEquals(listOf(shot), pastedUris())
        assertEquals("", draft.text.toString())
    }

    @Test
    fun pastedTextStillTypes() {
        show()
        clip(ClipData.newPlainText("note", "run the tests"))

        paste()

        assertEquals(emptyList<Uri>(), pastedUris())
        assertEquals("run the tests", draft.text.toString())
    }

    @Test
    fun aPasteWithTextAndAPictureSplitsBetweenTheDraftAndAttachments() {
        show()
        val data = ClipData(ClipDescription("Mixed", arrayOf("text/plain", "image/png")), ClipData.Item("run the tests"))
        data.addItem(ClipData.Item(shot))
        clip(data)

        paste()

        assertEquals(listOf(shot), pastedUris())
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

        paste()

        assertEquals(listOf(first, second), pastedUris())
        assertEquals("", draft.text.toString())
    }

    @Test
    fun anImagePasteWithoutAUriAttachesNothingAndKeepsItsText() {
        show()
        clip(ClipData(ClipDescription("No uri", arrayOf("image/png")), ClipData.Item("alt text")))

        paste()

        assertEquals(emptyList<Uri>(), pastedUris())
        assertEquals("alt text", draft.text.toString())
    }

    @Test
    fun aPastedPictureCarriesThePastesImageType() {
        show()
        clip(ClipData(ClipDescription("Screenshot", arrayOf("image/png")), ClipData.Item(shot)))

        paste()

        assertEquals(listOf("image/png"), pasted.flatMap { paste -> paste.images.map { it.mimeType } })
    }

    @Test
    fun aWildcardImageTypeIsNoTypeAtAll() {
        show()
        clip(ClipData(ClipDescription("Anything", arrayOf("image/*")), ClipData.Item(shot)))

        paste()

        assertEquals(listOf(null), pasted.flatMap { paste -> paste.images.map { it.mimeType } })
    }

    @Test
    fun textInThePicturesOwnClipItemStillTypes() {
        show()
        clip(ClipData(ClipDescription("Captioned", arrayOf("text/plain", "image/png")), ClipData.Item("look at this", null, shot)))

        paste()

        assertEquals(listOf(shot), pastedUris())
        assertEquals("look at this", draft.text.toString())
    }

    @Test
    fun anItemWhoseTextIsOnlyThePicturesAddressTypesNothing() {
        show()
        clip(ClipData(ClipDescription("Addressed", arrayOf("text/plain", "image/png")), ClipData.Item(shot.toString(), null, shot)))

        paste()

        assertEquals(listOf(shot), pastedUris())
        assertEquals("", draft.text.toString())
    }

    @Test
    fun aKeyboardsPictureKeepsTheKeyboardsReadGrant() {
        show()
        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.RequestFocus)
        compose.waitForIdle()
        val info = InputContentInfo(shot, ClipDescription("Sticker", arrayOf("image/png")))

        val committed = compose.runOnIdle {
            val view = checkNotNull(compose.activity.window.decorView.findFocus()) { "nothing has focus" }
            val connection = checkNotNull(view.onCreateInputConnection(EditorInfo())) { "the field gave no input connection" }
            connection.commitContent(info, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
        }
        compose.waitForIdle()

        assertTrue(committed)
        assertEquals(listOf(shot), pastedUris())
        assertSame(info, pasted.single().grant)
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

    private fun paste() {
        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.PasteText)
        compose.waitForIdle()
    }

    private fun clip(data: ClipData) {
        compose.activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(data)
    }
}

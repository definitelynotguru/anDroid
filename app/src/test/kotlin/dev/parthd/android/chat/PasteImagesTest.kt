package dev.parthd.android.chat

import dev.parthd.android.MachineId

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import dev.parthd.android.ui.theme.FactoryTheme
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A pasted picture's trip from the composer to the draft, and the keyboard grant it holds on the way. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h800dp")
class PasteImagesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    @Test
    fun aPastedPngWhoseProviderGivesNoTypeIsAttached() = runBlocking<Unit> {
        val chat = screen()

        paste("image/png", file("shot", png()))

        val draft = chat.draft.await { it.pending == 0 && (it.items.isNotEmpty() || it.skipped != null) }
        assertEquals(null, draft.skipped)
        assertEquals(listOf("shot"), draft.items.map { (it as Attachment.Image).name })
    }

    @Test
    fun elevenPastedPicturesStopAtTheCapWithTheUsualNotice() = runBlocking<Unit> {
        val chat = screen()

        paste("image/png", *Array(11) { file("shot${it + 1}", png()) })

        val draft = chat.draft.await { it.pending == 0 && it.skipped != null }
        assertEquals(MAX_ATTACHMENTS, draft.items.size)
        assertEquals(Skipped("shot11", SkipReason.OverLimit), draft.skipped)
        compose.onNodeWithText("Skipped shot11, over the limit of 10").assertIsDisplayed()
    }

    @Test
    fun aModelWithoutImageSupportBlocksAPastedPicture() = runBlocking<Unit> {
        val chat = screen(models = """{"models":[{"id":"m1","displayName":"Model One","noImageSupport":true}]}""")
        chat.models.await { it.isNotEmpty() }
        compose.onNode(hasSetTextAction()).performTextReplacement("What is this?")

        paste("image/png", file("shot", png()))
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        compose.waitForIdle()

        val reason = "Model One can't read images. Remove them or pick another model."
        compose.onNodeWithText(reason).assertIsDisplayed()
        compose.onNode(hasContentDescription("Send") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, reason)).assertIsNotEnabled()
    }

    @Test
    fun aPastedGifIsAttachedAndAnUnsupportedTypeIsSkipped() = runBlocking<Unit> {
        val chat = screen()

        paste("image/gif", file("wave", GIF))
        val gif = chat.draft.await { it.pending == 0 && it.items.size == 1 }
        paste("image/svg+xml", file("logo", "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()))

        val draft = chat.draft.await { it.pending == 0 && it.skipped != null }
        assertEquals(listOf("wave"), gif.items.map { (it as Attachment.Image).name })
        assertEquals(Skipped("logo", SkipReason.Unsupported), draft.skipped)
        compose.onNodeWithText("Skipped logo, unsupported format").assertIsDisplayed()
    }

    @Test
    fun aKeyboardsGrantIsReleasedOnceThePastedPictureIsInTheDraft() = runBlocking<Unit> {
        val chat = screen()
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        Robolectric.setupContentProvider(UntypedFileProvider::class.java, UntypedFileProvider.AUTHORITY)
        File(compose.activity.cacheDir, "sticker").writeBytes(png())
        val info = InputContentInfo(Uri.parse("content://${UntypedFileProvider.AUTHORITY}/sticker"), ClipDescription("Sticker", arrayOf("image/png")))
        info.recordGrant(calls)
        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.RequestFocus)
        compose.waitForIdle()

        val committed = compose.runOnIdle {
            val view = checkNotNull(compose.activity.window.decorView.findFocus()) { "nothing has focus" }
            val connection = checkNotNull(view.onCreateInputConnection(EditorInfo())) { "the field gave no input connection" }
            connection.commitContent(info, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
        }
        val draft = chat.draft.await { it.pending == 0 && (it.items.isNotEmpty() || it.skipped != null) }
        withTimeoutOrNull(5_000) { while ("release" !in calls) delay(20) }
        delay(300)

        assertTrue(committed)
        assertEquals(listOf("sticker"), draft.items.map { (it as Attachment.Image).name })
        assertEquals(listOf("take", "release"), calls.toList())
    }
    @Test
    fun aPastesGrantIsReleasedAfterItsBytesAreRead() = runBlocking<Unit> {
        val chat = chat()
        val released = CompletableDeferred<Unit>()

        chat.attachLater({ listOf(recorded("n.txt", "text/plain")) }) { events += "release"; released.complete(Unit) }

        withTimeout(5_000) { released.await() }
        assertEquals(listOf("read", "release"), events.toList())
    }

    @Test
    fun aPasteQueuedBehindASlowPickKeepsItsGrantUntilItIsRead() = runBlocking<Unit> {
        val chat = chat()
        val slow = CountDownLatch(1)
        val released = CompletableDeferred<Unit>()
        chat.attachLater({ slow.await(5, TimeUnit.SECONDS); emptyList() })

        chat.attachLater({ listOf(recorded("n.txt", "text/plain")) }) { events += "release"; released.complete(Unit) }
        delay(300)
        val whileWaiting = events.toList()
        slow.countDown()

        withTimeout(5_000) { released.await() }
        assertEquals(emptyList<String>(), whileWaiting)
        assertEquals(listOf("read", "release"), events.toList())
    }

    @Test
    fun aRejectedPasteReleasesItsGrantUnread() = runBlocking<Unit> {
        val chat = chat()
        val released = CompletableDeferred<Unit>()

        chat.attachLater({ listOf(recorded("a.zip", "application/zip")) }) { events += "release"; released.complete(Unit) }

        withTimeout(5_000) { released.await() }
        assertEquals(listOf("release"), events.toList())
        assertEquals(Skipped("a.zip", SkipReason.Unsupported), chat.draft.await { it.pending == 0 }.skipped)
    }

    @Test
    fun aPasteWhoseProviderFailsReleasesItsGrant() = runBlocking<Unit> {
        val chat = chat()
        val released = CompletableDeferred<Unit>()

        chat.attachLater({ error("the provider failed") }) { released.complete(Unit) }

        withTimeout(5_000) { released.await() }
    }

    @Test
    fun aPasteStillQueuedWhenTheChatClosesReleasesItsGrantUnread() = runBlocking<Unit> {
        val chat = chat()
        val slow = CountDownLatch(1)
        val started = CountDownLatch(1)
        val released = CompletableDeferred<Unit>()
        chat.attachLater({ started.countDown(); slow.await(5, TimeUnit.SECONDS); emptyList() })
        chat.attachLater({ listOf(recorded("n.txt", "text/plain")) }) { events += "release"; released.complete(Unit) }
        started.await(5, TimeUnit.SECONDS)

        chat.close()
        slow.countDown()

        withTimeout(5_000) { released.await() }
        delay(300)
        assertEquals(listOf("release"), events.toList())
    }

    @Test
    fun aPasteAfterTheChatClosesIsReleasedOnce() = runBlocking<Unit> {
        val chat = chat()
        chat.close()
        val releases = AtomicInteger()

        chat.attachLater({ listOf(recorded("n.txt", "text/plain")) }) { releases.incrementAndGet() }

        delay(300)
        assertEquals(1, releases.get())
        assertEquals(emptyList<String>(), events.toList())
    }

    /** Gives [this] a stand-in for the system's grant token, so taking and releasing the grant can be counted. */
    private fun InputContentInfo.recordGrant(calls: MutableList<String>) {
        val token = Class.forName("com.android.internal.inputmethod.IInputContentUriToken")
        val proxy = Proxy.newProxyInstance(token.classLoader, arrayOf(token)) { self, method, args ->
            when (method.name) {
                "take", "release" -> null.also { calls += method.name }
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                "toString" -> "recorded grant"
                else -> null
            }
        }
        InputContentInfo::class.java.getMethod("setUriToken", token).invoke(this, proxy)
    }

    private fun recorded(name: String, type: String) = PickedFile(name, type, 2) { events += "read"; "hi".toByteArray() }

    private fun chat(models: String? = null): ChatController {
        val daemon = ScriptedDaemon("[]", answers = models?.let { mapOf("daemon.list_models" to it) }.orEmpty())
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        cleanups += { chat.close() }
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        return chat
    }

    private fun screen(models: String? = null): ChatController = chat(models).also { chat ->
        compose.setContent { FactoryTheme { ChatScreen(chat, "Title", onBack = {}) } }
        compose.waitForIdle()
    }

    private fun file(name: String, bytes: ByteArray): File = File(folder.root, name).apply { writeBytes(bytes) }

    private fun paste(type: String, vararg files: File) {
        val data = ClipData(ClipDescription("Pasted", arrayOf(type)), ClipData.Item(Uri.fromFile(files.first())))
        files.drop(1).forEach { data.addItem(ClipData.Item(Uri.fromFile(it))) }
        compose.activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(data)
        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.PasteText)
        compose.waitForIdle()
    }

    private fun png(): ByteArray {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private companion object {
        val GIF: ByteArray = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7")
    }
}

/** Serves files from the cache folder and, like some keyboards' providers, gives no type for them. */
class UntypedFileProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(checkNotNull(context).cacheDir, checkNotNull(uri.lastPathSegment)), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        const val AUTHORITY = "dev.parthd.android.test.untyped"
    }
}

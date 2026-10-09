package dev.parthd.android.debug.export

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ExportIntentsTest {
    private val uri: Uri = Uri.parse("content://downloads/1")

    @Test
    fun shareIntentSendsTheZipThroughAChooserWithReadGrant() {
        val chooser = ExportIntents.shareIntent(uri)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.extras?.get(Intent.EXTRA_INTENT) as Intent
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("application/zip", send.type)
        assertEquals(uri, send.extras?.get(Intent.EXTRA_STREAM))
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun openIntentViewsTheZipWithReadGrant() {
        val open = ExportIntents.openIntent(uri)
        assertEquals(Intent.ACTION_VIEW, open.action)
        assertEquals(uri, open.data)
        assertEquals("application/zip", open.type)
        assertTrue(open.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }
}

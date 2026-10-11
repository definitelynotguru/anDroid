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

    @Test
    fun theDiagnosticsIssueCarriesOnlyAppAndDeviceFacts() {
        val facts = HeaderFacts("dev.parthd.android", "0.1.0", 7, "Google", "Pixel 6", 35, "15")
        val url = Uri.parse(ExportIntents.diagnosticsIssueUrl(facts))
        assertEquals("https://github.com/definitelynotguru/anDroid/issues/new", url.buildUpon().clearQuery().build().toString())
        assertEquals(setOf("title", "body"), url.queryParameterNames)
        assertEquals("Bug report: anDroid 0.1.0", url.getQueryParameter("title"))
        val body = checkNotNull(url.getQueryParameter("body"))
        assertTrue(body, "App: dev.parthd.android 0.1.0 (7)" in body)
        assertTrue(body, "Device: Google Pixel 6" in body)
        assertTrue(body, "Android: 15 (API 35)" in body)
        assertTrue(body, "Export logs" in body)
    }

    @Test
    fun awkwardFactsRoundTripExactly() {
        val facts = HeaderFacts("dev.parthd.android", "1.0 β&x=1#/", 7, "A&B", "Pixel 6 Pro/€ #1", 35, "15 ?beta+1")
        val url = Uri.parse(ExportIntents.diagnosticsIssueUrl(facts))
        assertEquals(setOf("title", "body"), url.queryParameterNames)
        assertEquals("Bug report: anDroid 1.0 β&x=1#/", url.getQueryParameter("title"))
        val lines = checkNotNull(url.getQueryParameter("body")).lines()
        assertTrue(lines.toString(), "App: dev.parthd.android 1.0 β&x=1#/ (7)" in lines)
        assertTrue(lines.toString(), "Device: A&B Pixel 6 Pro/€ #1" in lines)
        assertTrue(lines.toString(), "Android: 15 ?beta+1 (API 35)" in lines)
    }
}

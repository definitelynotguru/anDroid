package dev.parthd.android.debug.export

import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri

/** Intents for the exported zip. Pure builders so tests can read every field back. */
object ExportIntents {
    fun shareIntent(uri: Uri): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, null)
    }

    fun openIntent(uri: Uri): Intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "application/zip")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    const val NEW_ISSUE_URL = "https://github.com/definitelynotguru/anDroid/issues/new"

    /** A new GitHub issue prefilled with app and device facts only: no account, machine, or session data. */
    fun diagnosticsIssueUrl(facts: HeaderFacts): String {
        val body = """
            |**What happened**
            |
            |
            |
            |**Steps to reproduce**
            |
            |1.
            |
            |---
            |App: ${facts.packageName} ${facts.versionName} (${facts.versionCode})
            |Device: ${facts.manufacturer} ${facts.model}
            |Android: ${facts.release} (API ${facts.sdkInt})
            |
            |Please attach the zip from Export logs (saved in Download/anDroid).
        """.trimMargin()
        return NEW_ISSUE_URL.toUri().buildUpon()
            .appendQueryParameter("title", "Bug report: anDroid ${facts.versionName}")
            .appendQueryParameter("body", body)
            .build()
            .toString()
    }
}

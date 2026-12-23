package org.blindpilot.android.agent

import org.junit.Assert.*
import org.junit.Test

class TerminalTextTest {
    private fun text(vararg chunks: String) = TerminalText().apply { chunks.forEach(::append) }.lines

    @Test fun removesColorsAndTitles() = assertEquals(listOf("red plain", "next"), text("\u001b]0;title\u0007\u001b[1;31mred\u001b[0m plain\r\n\u001b(Bnext"))

    @Test fun sequencesSplitBetweenChunksAreStillRemoved() = assertEquals(listOf("ab", "c"), text("a\u001b", "[3", "1mb\u001b]0;ti", "tle\u001b", "\\\nc"))

    @Test fun progressReplacesTheSameLine() {
        assertEquals(listOf("100%"), text("10%\r50%\r100%"))
        assertEquals(listOf("ok"), text("working\r\u001b[Kok"))
        assertEquals(listOf("lx"), text("ls\bx"))
    }

    @Test fun oldLinesAreDroppedButStillCounted() {
        val text = TerminalText(limit = 3)
        repeat(10) { text.append("line $it\n") }
        assertEquals(listOf("line 8", "line 9", ""), text.lines)
        assertEquals(10, text.finished)
    }
}

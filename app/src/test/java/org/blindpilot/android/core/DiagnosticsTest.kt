package org.blindpilot.android.core

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DiagnosticsTest {
    private fun diagnostics(): Diagnostics {
        val dir = Files.createTempDirectory("diagnostics-test").toFile()
        return Diagnostics(dir)
    }

    @Test fun capTrimmingKeepsNewestLines() {
        val log = diagnostics()
        val filler = "x".repeat(90)
        for (i in 0 until 3000) log.record("entry %04d %s".format(i, filler))
        val text = log.read()
        assertTrue("log should be at most the cap plus one line, was ${text.length}", text.length <= Diagnostics.MAX_BYTES + 200)
        assertTrue(text.contains("entry 2999"))
        assertFalse(text.contains("entry 0000"))
    }

    @Test fun linesAreRedactedBeforeTheyAreStored() {
        val log = diagnostics()
        log.record("Request failed with Bearer abc123 attached")
        val text = log.read()
        assertFalse(text.contains("abc123"))
        assertTrue(text.contains("[redacted]"))
    }

    @Test fun sentStatusesAreSkipped() {
        val log = diagnostics()
        log.record("Sent: the user's private message text")
        log.record("Response complete")
        val text = log.read()
        assertFalse(text.contains("private message"))
        assertTrue(text.contains("Response complete"))
    }

    @Test fun clearEmptiesTheLog() {
        val dir = Files.createTempDirectory("diagnostics-clear").toFile()
        val log = Diagnostics(dir)
        log.record("something")
        log.clear()
        assertEquals("", log.read())
        assertTrue(File(dir, "diagnostics.log").length() == 0L)
    }
}

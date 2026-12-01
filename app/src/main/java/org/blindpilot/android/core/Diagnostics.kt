package org.blindpilot.android.core

import org.blindpilot.android.ChatController
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Thread-safe append-only diagnostics log at filesDir/diagnostics.log.
 * Every line is redacted with the same rule as user-facing errors before it is
 * written, and statuses starting with "Sent: " are never recorded because they
 * carry the user's message text. Capped at 256 KB; when the cap is exceeded the
 * newest half is kept.
 */
class Diagnostics(dir: File, private val redact: (String) -> String = { ChatController.safeError(IllegalArgumentException(it)) }) {
    private val file = File(dir, "diagnostics.log")

    @Synchronized fun record(text: String) {
        if (text.startsWith("Sent: ")) return
        val clean = redact(text).trim()
        if (clean.isEmpty()) return
        file.parentFile?.mkdirs()
        file.appendText(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) + " " + clean + "\n", Charsets.UTF_8)
        trimToCap()
    }

    @Synchronized fun read(): String = if (file.isFile) file.readText(Charsets.UTF_8) else ""

    @Synchronized fun clear() { if (file.exists()) file.writeText("") }

    private fun trimToCap() {
        if (file.length() <= MAX_BYTES) return
        val bytes = file.readBytes()
        var start = bytes.size - MAX_BYTES / 2
        // Start on a line boundary so no partial line survives.
        while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
        if (start < bytes.size) start++
        file.writeBytes(bytes.copyOfRange(start.coerceAtMost(bytes.size), bytes.size))
    }

    companion object { const val MAX_BYTES = 256 * 1024 }
}

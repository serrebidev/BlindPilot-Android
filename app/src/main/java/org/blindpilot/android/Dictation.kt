package org.blindpilot.android

/**
 * Text handling for the composer's Dictate button. The button launches the
 * system speech recognition UI (RecognizerIntent), so the recognition app
 * handles the microphone itself and this app needs no audio permission.
 * Recognized words are only ever added to the composer text here; sending
 * stays a separate, explicit action by the user.
 */
object Dictation {

    /**
     * Returns [existing] with the [dictated] words appended at the end.
     * Existing text is kept exactly as it was; a single space is inserted
     * between it and the new words unless it is empty or already ends with
     * whitespace. Blank dictated text changes nothing.
     */
    fun append(existing: String, dictated: String): String {
        val words = dictated.trim()
        if (words.isEmpty()) return existing
        if (existing.isEmpty()) return words
        return if (existing.last().isWhitespace()) existing + words else "$existing $words"
    }
}
